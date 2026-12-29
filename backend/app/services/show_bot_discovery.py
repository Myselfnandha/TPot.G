"""
Show Tracking Bot Discovery & Auto-Join service.

Given a tracked show rule from `SeriesTrackerService`:
1. Persists a user-scoped list of configured Telegram search bot dialogs.
2. Auto-detects bot dialogs from the user's Telegram client so the UI can pre-list them.
3. Sends the show title to each configured bot as plain text, waits up to ~15s for replies,
   and extracts `t.me` invite/username links and inline-button URLs.
4. For private invites (`t.me/+hash`, `t.me/joinchat/hash`):
   - Calls `CheckChatInviteRequest(hash)` first; skips if `request_needed` is True.
   - Otherwise calls `ImportChatInviteRequest(hash)`, inspects recent messages immediately,
     and calls `LeaveChannelRequest` if no matching video/file for the show is found.
5. For public `@username` / `t.me/<username>` chats:
   - Inspects recent messages BEFORE joining.
   - Calls `JoinChannelRequest` ONLY if a matching video/file for the show is found.
6. Stops early when EITHER:
   - a matching release meets the show's preferred/target quality (default >= 1080p), OR
   - 3 matching chats containing the show's files have been joined.
7. Tracks per-show discovery state & logs in SQLite, supports one-time discovery for
   undiscovered shows, and periodic re-discovery when no new files have been posted for
   a configurable threshold (default 5 days, clamped to 5-7 days).
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import random
import re
import sqlite3
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple, Union

import aiosqlite
from telethon import errors as telethon_errors
from telethon.tl.functions.channels import JoinChannelRequest, LeaveChannelRequest
from telethon.tl.functions.contacts import SearchRequest as ContactsSearchRequest
from telethon.tl.functions.messages import CheckChatInviteRequest, ImportChatInviteRequest
from telethon.tl.types import (
    Channel,
    MessageEntityTextUrl,
    MessageEntityUrl,
    User,
)

from app.config import SUITE_DB_PATH
from app.services.series_tracker import (
    _extract_video_metadata,
    _match_show_tokens,
    parse_episode_release,
)
from app.services.show_metadata import (
    build_file_match_profile,
    build_show_search_queries,
    has_year_mismatch,
    lookup_show_metadata,
)

logger = logging.getLogger("show_bot_discovery")

DEFAULT_REPLY_WAIT_SECS = 15.0
DEFAULT_RPC_TIMEOUT_SECS = 20.0
DEFAULT_TARGET_QUALITY = 1080
DEFAULT_MAX_JOINED_CHATS = 3
DEFAULT_STALE_DAYS = 5
MIN_STALE_DAYS = 5
MAX_STALE_DAYS = 7
DEFAULT_INSPECT_LIMIT = 40

DEFAULT_MAX_JOINS_PER_DAY = 8
DEFAULT_MAX_JOINS_PER_HOUR = 3
DEFAULT_MAX_LEAVES_PER_DAY = 5
DEFAULT_MAX_PRIVATE_TRIALS = 2
DEFAULT_REJECTED_TTL_DAYS = 30

BOT_DELAY_RANGE = (10.0, 25.0)
CHECK_INVITE_DELAY_RANGE = (3.0, 8.0)
JOIN_DELAY_RANGE = (20.0, 60.0)
BEFORE_LEAVE_DELAY_RANGE = (15.0, 30.0)
FLOOD_WAIT_BUFFER_RANGE = (30.0, 120.0)

_PLACEHOLDER_REPLY_RE = re.compile(
    r"\b(?:searching|please\s+wait|loading|fetching|processing|looking\s+up|finding|just\s+a\s+moment|wait\s+a\s+sec)\b",
    re.IGNORECASE,
)
_COMMAND_HINT_RE = re.compile(
    r"(?<![A-Za-z0-9_])(/(?:search|find|movie|series|get|file|f|s))\b",
    re.IGNORECASE,
)
_HISTORY_CMD_QUERY_RE = re.compile(
    r"^\s*(/(?:search|find|movie|series|get|file|f|s))\s+\S+",
    re.IGNORECASE,
)
_IGNORED_BOT_CMDS: Set[str] = {
    "/start",
    "/help",
    "/settings",
    "/about",
    "/ping",
    "/id",
    "/menu",
    "/cancel",
}
_COMMAND_PRIORITY = (
    "/search",
    "/find",
    "/movie",
    "/series",
    "/get",
    "/file",
    "/f",
    "/s",
)
_CALLBACK_HINT_RE = re.compile(
    r"\b(?:search|result|results|file|files|download|episode|episodes|season|movie|series|show|get|1080p?|720p?|next)\b",
    re.IGNORECASE,
)
_CHAT_NAME_PREFIX_RE = re.compile(
    r"^(?:channel|group|chat|title|name|result|found)\s*[:\-–—]\s*",
    re.IGNORECASE,
)
_CHAT_NAME_NOISE_RE = re.compile(
    r"^(?:join|next|prev|previous|back|close|cancel|ok|yes|no|more|menu|home|start|help|usage|info|settings|search|results?|no\s+results?|not\s+found|sorry|error|try\s+again|page\s+\d+(?:/\d+)?|click\s+here|tap\s+here|select|choose|open|view|share|download|get\s+file|files?)$",
    re.IGNORECASE,
)
_LEADING_BULLET_RE = re.compile(r"^[\s\d\.\)\]\(\-–—•·\*▸►➤➔📺🎬📁📂📢👥🔗]+")

_RESERVED_TME_PATHS: Set[str] = {
    "s",
    "c",
    "addstickers",
    "addemoji",
    "addtheme",
    "setlanguage",
    "share",
    "iv",
    "proxy",
    "socks",
    "login",
    "joinchat",
    "contact",
    "confirmphone",
    "boost",
    "giftcode",
    "nft",
    "bg",
    "addlist",
}

_PRIVATE_INVITE_RE = re.compile(
    r"(?:https?://)?(?:t\.me|telegram\.me)/(?:\+|joinchat/)([A-Za-z0-9_-]+)",
    re.IGNORECASE,
)
_PUBLIC_TME_RE = re.compile(
    r"(?:https?://)?(?:t\.me|telegram\.me)/([A-Za-z][A-Za-z0-9_]{3,31})(?:/\d+)?(?=[/?#\s\"'<>),.]|$)",
    re.IGNORECASE,
)
_AT_USERNAME_RE = re.compile(r"(?<![A-Za-z0-9_])@([A-Za-z][A-Za-z0-9_]{3,31})\b")
_SPAM_LINK_RE = re.compile(
    r"(?:crypto|payment|pay|shop|bet|casino|earn|promo|sponsor|adult|hot_actress|porn|xxx|vip_pay|buy_now)",
    re.IGNORECASE,
)
_SPAM_LABEL_RE = re.compile(
    r"\b(?:crypto|payment|pay|shop|bet|casino|earn|promo|sponsor|adult|hot[\s_]*actress|porn|xxx|buy|subscribe|join\s+channel|backup|donate)\b",
    re.IGNORECASE,
)
_FOREIGN_CONCAT_MARKERS: Tuple[str, ...] = (
    "mexico",
    "mexican",
    "espanol",
    "spanish",
    "latino",
    "latina",
    "castellano",
    "brasil",
    "brazil",
    "portugues",
    "portuguese",
    "french",
    "francais",
    "german",
    "deutsch",
    "italian",
    "italiano",
    "turkish",
    "turkce",
    "russian",
    "arabic",
    "korean",
    "japanese",
    "tagalog",
    "pinoy",
    "filipino",
    "indonesian",
    "polish",
    "vietnamese",
    "colombia",
    "argentina",
    "espana",
    "australia",
)
_FOREIGN_WORD_MARKERS: Tuple[str, ...] = (
    "urdu",
    "thai",
    "dutch",
    "peru",
    "chile",
    "spain",
    "uk",
    "usa",
)
_FOREIGN_WORD_RE = re.compile(
    r"(?<![a-z])(?:" + "|".join(_FOREIGN_WORD_MARKERS) + r")(?![a-z])",
    re.IGNORECASE,
)
_DEAD_CANDIDATE_RE = re.compile(
    r"(?:no\s+user\s+has\s+.*?\s+as\s+username|"
    r"cannot\s+find\s+any\s+entity\s+corresponding\s+to|"
    r"nobody\s+is\s+using\s+this\s+username|"
    r"username\s+is\s+(?:not\s+occupied|invalid)|"
    r"invite\s+hash\s+(?:has\s+expired|is\s+invalid)|"
    r"the\s+channel\s+specified\s+is\s+private)",
    re.IGNORECASE,
)
_DEAD_CANDIDATE_ERRORS = tuple(
    cls
    for cls in (
        getattr(telethon_errors, "UsernameNotOccupiedError", None),
        getattr(telethon_errors, "UsernameInvalidError", None),
        getattr(telethon_errors, "InviteHashExpiredError", None),
        getattr(telethon_errors, "InviteHashInvalidError", None),
        getattr(telethon_errors, "ChannelPrivateError", None),
    )
    if cls is not None
)


def _is_dead_candidate_error(exc: Exception) -> bool:
    """Return True if an exception represents a dead/unresolvable/private Telegram candidate link."""
    if _DEAD_CANDIDATE_ERRORS and isinstance(exc, _DEAD_CANDIDATE_ERRORS):
        return True
    return bool(_DEAD_CANDIDATE_RE.search(str(exc or "")))


def _has_foreign_region_mismatch(
    candidate_text: str,
    rule_title: str,
    aliases: Sequence[str] = (),
    rule_language: Optional[str] = None,
) -> Optional[str]:
    """Return the mismatched foreign region/language marker if candidate conflicts with the show."""
    if not candidate_text:
        return None
    cand_low = str(candidate_text).lower()
    allowed_blob = " ".join(
        [str(rule_title or ""), *(str(a) for a in (aliases or [])), str(rule_language or "")]
    ).lower()

    for marker in _FOREIGN_CONCAT_MARKERS:
        if marker in cand_low and marker not in allowed_blob:
            return marker
    for m in _FOREIGN_WORD_RE.finditer(cand_low):
        marker = m.group(0).lower()
        if marker not in allowed_blob:
            return marker
    return None


@dataclass(frozen=True)
class DiscoveryCandidate:
    """A chat/invite link extracted from a search bot's reply."""

    kind: str
    value: str
    raw_url: str
    source_bot: str = ""


def _slice_utf16(text: str, offset: int, length: int) -> str:
    """Slice a string using Telegram's UTF-16 code unit offsets safely."""
    if not text or length <= 0 or offset < 0:
        return ""
    try:
        encoded = text.encode("utf-16-le")
        start = offset * 2
        end = (offset + length) * 2
        if start >= len(encoded):
            return ""
        return encoded[start:end].decode("utf-16-le", errors="ignore")
    except Exception:
        return text[offset : offset + length]


def extract_tme_candidates(
    text: str,
    buttons: Optional[Sequence[Any]] = None,
    source_bot: str = "",
    entities: Optional[Sequence[Any]] = None,
) -> List[DiscoveryCandidate]:
    """Extract deduplicated t.me private invite hashes and public usernames from text, entities, and inline buttons."""
    blobs: List[str] = []
    if text:
        blobs.append(text)
    if entities:
        for ent in entities:
            if isinstance(ent, MessageEntityTextUrl) or (
                hasattr(ent, "url") and getattr(ent, "url", None)
            ):
                ent_url = getattr(ent, "url", None)
                if ent_url:
                    blobs.append(str(ent_url))
            elif isinstance(ent, MessageEntityUrl) and text:
                ent_offset = int(getattr(ent, "offset", 0) or 0)
                ent_length = int(getattr(ent, "length", 0) or 0)
                sliced = _slice_utf16(text, ent_offset, ent_length)
                if sliced:
                    blobs.append(sliced)
            elif isinstance(ent, dict):
                ent_url = ent.get("url")
                if ent_url:
                    blobs.append(str(ent_url))
    if buttons:
        for row in buttons:
            items = row if isinstance(row, (list, tuple)) else [row]
            for btn in items:
                url = getattr(btn, "url", None)
                if not url and isinstance(btn, dict):
                    url = btn.get("url")
                if url:
                    blobs.append(str(url))

    seen: Set[Tuple[str, str]] = set()
    results: List[DiscoveryCandidate] = []

    for blob in blobs:
        for m in _PRIVATE_INVITE_RE.finditer(blob):
            inv_hash = m.group(1)
            key = ("private_invite", inv_hash)
            if key not in seen:
                seen.add(key)
                results.append(
                    DiscoveryCandidate(
                        kind="private_invite",
                        value=inv_hash,
                        raw_url=m.group(0),
                        source_bot=source_bot,
                    )
                )

        # skip t.me system paths like /joinchat, /addstickers, /share
        for m in _PUBLIC_TME_RE.finditer(blob):
            username = m.group(1).lower()
            if username in _RESERVED_TME_PATHS or _SPAM_LINK_RE.search(username):
                continue
            key = ("public_username", username)
            if key not in seen:
                seen.add(key)
                results.append(
                    DiscoveryCandidate(
                        kind="public_username",
                        value=username,
                        raw_url=m.group(0),
                        source_bot=source_bot,
                    )
                )

        for m in _AT_USERNAME_RE.finditer(blob):
            username = m.group(1).lower()
            if username in _RESERVED_TME_PATHS or _SPAM_LINK_RE.search(username):
                continue
            key = ("public_username", username)
            if key not in seen:
                seen.add(key)
                results.append(
                    DiscoveryCandidate(
                        kind="public_username",
                        value=username,
                        raw_url=f"@{m.group(1)}",
                        source_bot=source_bot,
                    )
                )

    return results


def _clamp_stale_days(days: int) -> int:
    try:
        val = int(days)
    except (TypeError, ValueError):
        return DEFAULT_STALE_DAYS
    return max(MIN_STALE_DAYS, min(MAX_STALE_DAYS, val))


def _matches_search_bot(title: str, username: Optional[str] = None) -> bool:
    """Return True if a bot's display name or username references 'search' (case-insensitive)."""
    title_l = (title or "").lower()
    user_l = (username or "").lower()
    return "search" in title_l or "search" in user_l


def _is_skipped_bot_entity(entity: Any, dialog: Any = None) -> bool:
    """Skip deleted, blocked, scam, or fake bot entities."""
    if getattr(entity, "deleted", False):
        return True
    if getattr(entity, "blocked", False) or (dialog is not None and getattr(dialog, "blocked", False)):
        return True
    if getattr(entity, "scam", False) or getattr(entity, "fake", False):
        return True
    return False


def _normalize_username(value: Optional[str]) -> str:
    if not value:
        return ""
    return str(value).strip().lstrip("@").lower()


def _is_self_bot_candidate(
    cand: DiscoveryCandidate,
    bot_usernames: Set[str],
) -> bool:
    if cand.kind != "public_username":
        return False
    return _normalize_username(cand.value) in bot_usernames


def _is_channel_or_supergroup(entity: Any, bot_id_str: str = "") -> bool:
    """Verify entity is a Telegram channel/supergroup (not a User or bot)."""
    if entity is None:
        return False
    if bot_id_str and str(getattr(entity, "id", "")) == bot_id_str:
        return False
    if getattr(entity, "bot", False) or getattr(entity, "is_self", False):
        return False
    if isinstance(entity, User):
        return False
    if isinstance(entity, Channel):
        return bool(getattr(entity, "broadcast", False) or getattr(entity, "megagroup", False))
    # For lightweight fake/mock entities in tests:
    if hasattr(entity, "broadcast") or hasattr(entity, "megagroup"):
        return bool(getattr(entity, "broadcast", False) or getattr(entity, "megagroup", False))
    if hasattr(entity, "first_name") and not hasattr(entity, "title"):
        return False
    return True


def _is_placeholder_reply(msg: Any) -> bool:
    """Return True if a bot reply looks like a temporary 'searching...' placeholder."""
    text = (getattr(msg, "raw_text", None) or getattr(msg, "message", None) or "").strip()
    if not text:
        return False
    if getattr(msg, "buttons", None):
        return False
    is_vid, *_ = _extract_video_metadata(msg)
    if is_vid:
        return False
    entities = getattr(msg, "entities", None)
    if extract_tme_candidates(text, buttons=None, entities=entities):
        return False
    return bool(_PLACEHOLDER_REPLY_RE.search(text))


def _extract_command_hint(replies: Sequence[Any]) -> Optional[str]:
    """Extract a search-like bot command hint (e.g. '/search', '/find') from help/usage replies."""
    found: Set[str] = set()
    for reply in replies:
        text = getattr(reply, "raw_text", None) or getattr(reply, "message", None) or ""
        if not text:
            continue
        for match in _COMMAND_HINT_RE.finditer(text):
            found.add(match.group(1).lower())
    if not found:
        return None
    for cmd in _COMMAND_PRIORITY:
        if cmd in found:
            return cmd
    return sorted(found)[0]


def _build_query_text(method: str, query: str) -> str:
    if method and method.startswith("cmd:/"):
        return f"{method[4:]} {query}"
    return query


def _find_best_callback_button(
    replies: Sequence[Any],
    rule_title: str,
    aliases: Optional[Sequence[str]] = None,
) -> Optional[Any]:
    """Pick the best clickable non-URL inline button that matches the query or search/files hints."""
    tokens = {
        tok
        for part in [rule_title, *(aliases or [])]
        for tok in re.findall(r"[a-z0-9]+", str(part).lower())
        if len(tok) >= 2
    }
    best_btn = None
    best_score = 0
    for reply in replies:
        buttons = getattr(reply, "buttons", None)
        if not buttons:
            continue
        for row in buttons:
            items = row if isinstance(row, (list, tuple)) else [row]
            for btn in items:
                if getattr(btn, "url", None) or (isinstance(btn, dict) and btn.get("url")):
                    continue
                if not hasattr(btn, "click") or not callable(getattr(btn, "click", None)):
                    continue
                label = str(getattr(btn, "text", None) or "").strip()
                if not label:
                    continue
                if _SPAM_LABEL_RE.search(label):
                    continue
                label_l = label.lower()
                score = 0
                if tokens:
                    tok_hits = sum(1 for tok in tokens if tok in label_l)
                    if tok_hits > 0:
                        score += tok_hits * 3
                if _CALLBACK_HINT_RE.search(label_l):
                    score += 2
                if score > best_score:
                    best_score = score
                    best_btn = btn
    return best_btn


def _extract_chat_name_candidates(
    replies: Sequence[Any],
    source_bot: str = "",
    max_candidates: int = 5,
) -> List[DiscoveryCandidate]:
    """Extract clean channel/group title candidates from reply text lines and callback button labels."""
    raw_items: List[str] = []
    for reply in replies:
        text = getattr(reply, "raw_text", None) or getattr(reply, "message", None) or ""
        if text:
            for line in str(text).splitlines():
                raw_items.append(line)
        buttons = getattr(reply, "buttons", None)
        if buttons:
            for row in buttons:
                items = row if isinstance(row, (list, tuple)) else [row]
                for btn in items:
                    if getattr(btn, "url", None) or (isinstance(btn, dict) and btn.get("url")):
                        continue
                    label = getattr(btn, "text", None) or (btn.get("text") if isinstance(btn, dict) else None)
                    if label:
                        raw_items.append(str(label))

    results: List[DiscoveryCandidate] = []
    seen: Set[str] = set()
    for item in raw_items:
        if len(results) >= max_candidates:
            break
        cleaned = _LEADING_BULLET_RE.sub("", item.strip()).strip(" \"'`")
        cleaned = _CHAT_NAME_PREFIX_RE.sub("", cleaned).strip(" \"'`")
        if not cleaned or len(cleaned) < 3 or len(cleaned) > 64:
            continue
        low = cleaned.lower()
        if low.startswith("/") or "http://" in low or "https://" in low or "t.me/" in low or "telegram.me/" in low:
            continue
        if _CHAT_NAME_NOISE_RE.match(cleaned) or _PLACEHOLDER_REPLY_RE.search(cleaned):
            continue
        if re.fullmatch(r"page\s*\d+(?:\s*/\s*\d+)?", low):
            continue
        alnum_chars = [c for c in cleaned if c.isalnum()]
        if len(alnum_chars) < 3:
            continue
        # Skip plain usage sentences that contain command hints.
        if _COMMAND_HINT_RE.search(cleaned):
            continue
        if low in seen:
            continue
        seen.add(low)
        results.append(
            DiscoveryCandidate(
                kind="chat_name",
                value=cleaned,
                raw_url=cleaned,
                source_bot=source_bot,
            )
        )
    return results


def _chat_title_matches_candidate(title: str, candidate_name: str) -> bool:
    """Return True if a resolved Telegram chat title reasonably matches the candidate name."""
    t_norm = re.sub(r"[^a-z0-9]+", " ", (title or "").lower()).strip()
    c_norm = re.sub(r"[^a-z0-9]+", " ", (candidate_name or "").lower()).strip()
    if not t_norm or not c_norm:
        return False
    if c_norm in t_norm or t_norm in c_norm:
        return True
    c_tokens = [tok for tok in c_norm.split() if len(tok) >= 2]
    if not c_tokens:
        return False
    t_tokens = set(t_norm.split())
    hits = sum(1 for tok in c_tokens if tok in t_tokens)
    return hits >= max(1, (len(c_tokens) + 1) // 2)


def _merge_joined_chats(
    existing: Sequence[Dict[str, Any]],
    new_items: Sequence[Dict[str, Any]],
) -> List[Dict[str, Any]]:
    """Merge and deduplicate joined_chats entries while preserving existing history."""
    merged: List[Dict[str, Any]] = []
    seen_keys: Set[Tuple[str, str]] = set()
    for item in [*existing, *new_items]:
        if not isinstance(item, dict):
            continue
        cid = str(item.get("id") or "").strip()
        cand = str(item.get("candidate") or "").strip().lower()
        key = (cid, cand) if (cid or cand) else (str(item.get("title") or ""), "")
        if key in seen_keys:
            continue
        seen_keys.add(key)
        merged.append(item)
    return merged


async def _with_rpc_timeout(coro: Any, timeout: float = DEFAULT_RPC_TIMEOUT_SECS) -> Any:
    """Await a Telethon RPC coroutine with a strict timeout so _serial_lock cannot wedge."""
    return await asyncio.wait_for(coro, timeout=timeout)


def _target_quality_for_rule(rule: Dict[str, Any]) -> int:
    pref = int(rule.get("preferred_quality") or 0)
    if pref > 0:
        return pref
    min_q = int(rule.get("min_quality") or 0)
    if min_q >= DEFAULT_TARGET_QUALITY:
        return min_q
    return DEFAULT_TARGET_QUALITY


def _inspect_messages_for_show(
    messages: Sequence[Any],
    rule_title: str,
    aliases: List[str],
    last_season: int = 0,
    last_episode: int = 0,
    ended_seasons: Optional[Sequence[int]] = None,
    rule_language: Optional[str] = None,
    chat_title: str = "",
    chat_username: str = "",
    chat_about: str = "",
    match_profile: Optional[Dict[str, Any]] = None,
) -> Tuple[int, int, Optional[Dict[str, Any]]]:
    """Inspect a sequence of Telethon messages for matching video/files of a tracked show.

    Returns `(match_count, best_resolution, best_sample_dict_or_none)`.
    """
    profile = match_profile or build_file_match_profile(
        {
            "title": rule_title,
            "aliases": aliases,
            "language": rule_language,
            "ended_seasons": ended_seasons,
        }
    )
    eff_language = profile.get("language") or rule_language
    chat_meta = " ".join(part for part in (chat_title, chat_username, chat_about) if part)
    if chat_meta and _has_foreign_region_mismatch(chat_meta, rule_title, aliases, eff_language):
        return 0, 0, None

    match_count = 0
    best_res = 0
    best_score = -1
    best_sample: Optional[Dict[str, Any]] = None
    ended_set = {int(s) for s in (ended_seasons or profile.get("ended_seasons") or [])}

    for msg in messages or []:
        is_vid, fname, size, width, height, duration, caption = _extract_video_metadata(msg)
        if not is_vid:
            continue
        if _has_foreign_region_mismatch(fname, rule_title, aliases, eff_language):
            continue
        if caption and _has_foreign_region_mismatch(caption, rule_title, aliases, eff_language):
            continue
        if has_year_mismatch(fname, profile):
            continue
        parsed = parse_episode_release(
            fname,
            file_size=size,
            video_width=width,
            video_height=height,
            caption=caption,
            duration=duration,
        )
        if not parsed.is_series:
            continue
        if not _match_show_tokens(parsed, rule_title, aliases):
            continue
        eff_season = parsed.season
        if not parsed.season_explicit and last_season > 1 and last_episode > 0 and parsed.episode_end > last_episode:
            eff_season = last_season
        if eff_season in ended_set:
            continue
        if last_season > 0 or last_episode > 0:
            if parsed.episode_start == 0 and parsed.episode_end == 0:
                if not (eff_season > last_season or (eff_season == last_season and last_episode == 0)):
                    continue
            elif (eff_season, parsed.episode_end) <= (last_season, last_episode):
                continue
        match_count += 1
        if parsed.resolution > best_res or (
            parsed.resolution == best_res and parsed.quality_score > best_score
        ):
            best_res = parsed.resolution
            best_score = parsed.quality_score
            best_sample = {
                "filename": fname,
                "episode_label": parsed.episode_label,
                "resolution": parsed.resolution,
                "quality_label": parsed.quality_label,
                "file_size": parsed.file_size,
                "message_id": getattr(msg, "id", None),
            }

    return match_count, best_res, best_sample


class ShowBotDiscoveryService:
    """Manages search bot configuration, bot-based show discovery, and auto-join logs."""

    def __init__(self, db_path: Optional[Path] = None, delay_scale: float = 1.0):
        self.db_path: Path = Path(db_path) if db_path else SUITE_DB_PATH
        self.delay_scale: float = max(0.0, float(delay_scale))
        self._init_schema_sync()
        self._serial_lock = asyncio.Lock()
        self._running_rules: Set[Tuple[str, str]] = set()
        self._background_tasks: Dict[Tuple[str, str], asyncio.Task] = {}
        self._history_checked_bots: Set[Tuple[str, str]] = set()

    async def _jitter_sleep(self, low: float, high: float) -> None:
        if self.delay_scale <= 0.0:
            return
        delay = random.uniform(low, high) * self.delay_scale
        if delay > 0:
            await asyncio.sleep(delay)

    def _init_schema_sync(self) -> None:
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        with sqlite3.connect(str(self.db_path), timeout=10.0) as conn:
            conn.execute("PRAGMA busy_timeout=10000;")
            conn.execute("PRAGMA journal_mode=WAL;")
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS show_discovery_config (
                    user_id TEXT PRIMARY KEY,
                    bot_ids_json TEXT NOT NULL DEFAULT '[]',
                    bots_configured INTEGER NOT NULL DEFAULT 0,
                    stale_days INTEGER NOT NULL DEFAULT 5,
                    public_only INTEGER NOT NULL DEFAULT 0,
                    paused_until REAL NOT NULL DEFAULT 0,
                    paused_reason TEXT DEFAULT NULL,
                    updated_at REAL NOT NULL
                );
                """
            )
            for col_name, col_def in (
                ("bots_configured", "INTEGER NOT NULL DEFAULT 0"),
                ("public_only", "INTEGER NOT NULL DEFAULT 0"),
                ("paused_until", "REAL NOT NULL DEFAULT 0"),
                ("paused_reason", "TEXT DEFAULT NULL"),
            ):
                try:
                    conn.execute(f"ALTER TABLE show_discovery_config ADD COLUMN {col_name} {col_def};")
                except sqlite3.OperationalError:
                    pass
            conn.execute(
                """
                UPDATE show_discovery_config
                SET bots_configured = 1
                WHERE bots_configured = 0
                  AND bot_ids_json IS NOT NULL
                  AND TRIM(bot_ids_json) NOT IN ('', '[]');
                """
            )
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS show_discovery_seen_candidates (
                    user_id TEXT NOT NULL DEFAULT 'default',
                    kind TEXT NOT NULL,
                    value TEXT NOT NULL,
                    status TEXT NOT NULL,
                    reason TEXT DEFAULT '',
                    checked_at REAL NOT NULL,
                    PRIMARY KEY (user_id, kind, value)
                );
                """
            )
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS show_discovery_actions (
                    id TEXT PRIMARY KEY,
                    user_id TEXT NOT NULL DEFAULT 'default',
                    action_type TEXT NOT NULL,
                    rule_id TEXT DEFAULT '',
                    created_at REAL NOT NULL
                );
                """
            )
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_discovery_actions_user ON show_discovery_actions(user_id, action_type, created_at DESC);"
            )
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS show_discovery_state (
                    rule_id TEXT NOT NULL,
                    user_id TEXT NOT NULL DEFAULT 'default',
                    status TEXT NOT NULL DEFAULT 'idle',
                    last_discovered_at REAL NOT NULL DEFAULT 0,
                    last_reason TEXT DEFAULT '',
                    joined_count INTEGER NOT NULL DEFAULT 0,
                    best_resolution INTEGER NOT NULL DEFAULT 0,
                    target_quality INTEGER NOT NULL DEFAULT 1080,
                    met_target_quality INTEGER NOT NULL DEFAULT 0,
                    joined_chats_json TEXT NOT NULL DEFAULT '[]',
                    last_error TEXT DEFAULT NULL,
                    updated_at REAL NOT NULL,
                    PRIMARY KEY (rule_id, user_id)
                );
                """
            )
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS show_discovery_logs (
                    id TEXT PRIMARY KEY,
                    rule_id TEXT NOT NULL,
                    user_id TEXT NOT NULL DEFAULT 'default',
                    bot_ref TEXT DEFAULT '',
                    candidate TEXT DEFAULT '',
                    candidate_kind TEXT DEFAULT '',
                    action TEXT NOT NULL,
                    detail TEXT DEFAULT '',
                    resolution INTEGER NOT NULL DEFAULT 0,
                    match_count INTEGER NOT NULL DEFAULT 0,
                    created_at REAL NOT NULL
                );
                """
            )
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_discovery_logs_rule ON show_discovery_logs(rule_id, user_id, created_at DESC);"
            )
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS show_bot_profiles (
                    user_id TEXT NOT NULL DEFAULT 'default',
                    bot_ref TEXT NOT NULL,
                    search_method TEXT NOT NULL DEFAULT 'plain',
                    success_count INTEGER NOT NULL DEFAULT 0,
                    last_used_at REAL NOT NULL DEFAULT 0,
                    updated_at REAL NOT NULL DEFAULT 0,
                    PRIMARY KEY (user_id, bot_ref)
                );
                """
            )
            conn.execute(
                """
                UPDATE show_discovery_state
                SET status = 'interrupted',
                    last_error = COALESCE(NULLIF(last_error, ''), 'Interrupted by server restart')
                WHERE status = 'running';
                """
            )
            conn.commit()

    async def get_bot_search_method(self, user_id: str, bot_ref: str) -> str:
        """Return the learned search method for a bot (defaults to 'plain')."""
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            cur = await db.execute(
                """
                SELECT search_method FROM show_bot_profiles
                WHERE user_id = ? AND bot_ref = ?;
                """,
                (user_id, str(bot_ref)),
            )
            row = await cur.fetchone()
        return str(row[0]) if row and row[0] else "plain"

    async def set_bot_search_method(
        self,
        user_id: str,
        bot_ref: str,
        method: str,
        success: bool = True,
    ) -> None:
        """Persist a bot's learned search method and success count."""
        now = time.time()
        clean_method = str(method or "plain").strip() or "plain"
        inc = 1 if success else 0
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            await db.execute(
                """
                INSERT INTO show_bot_profiles (user_id, bot_ref, search_method, success_count, last_used_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(user_id, bot_ref) DO UPDATE SET
                    search_method = excluded.search_method,
                    success_count = show_bot_profiles.success_count + excluded.success_count,
                    last_used_at = excluded.last_used_at,
                    updated_at = excluded.updated_at;
                """,
                (user_id, str(bot_ref), clean_method, inc, now, now),
            )
            await db.commit()

    async def infer_bot_search_method_from_history(
        self,
        client: Any,
        user_id: str,
        bot_ref: str,
        bot_peer: Any,
        limit: int = 30,
    ) -> str:
        """Infer a bot's preferred search method from recent read-only chat history.

        Never sends messages. Persists the inferred method in `show_bot_profiles`
        and marks the bot as inspected in memory so history is not re-scanned on every query.
        """
        bot_ref_str = str(bot_ref)
        cache_key = (user_id, bot_ref_str)
        self._history_checked_bots.add(cache_key)

        if client is None or not hasattr(client, "get_messages"):
            return "plain"

        try:
            history = await _with_rpc_timeout(client.get_messages(bot_peer, limit=limit))
        except Exception as exc:
            logger.debug("History read failed for bot %s: %s", bot_ref_str, exc)
            return "plain"

        messages = list(history or [])
        if not messages:
            return "plain"

        cmd_counts: Dict[str, int] = {}
        plain_count = 0
        via_bot_count = 0
        direct_file_count = 0
        link_count = 0
        callback_btn_count = 0

        for msg in messages:
            text = (getattr(msg, "raw_text", None) or getattr(msg, "message", None) or "").strip()
            is_out = bool(getattr(msg, "out", False))
            if is_out:
                if not text:
                    continue
                first_tok = text.split(None, 1)[0].split("@", 1)[0].lower()
                if first_tok in _IGNORED_BOT_CMDS:
                    continue
                m = _HISTORY_CMD_QUERY_RE.match(text)
                if m:
                    cmd = m.group(1).lower()
                    cmd_counts[cmd] = cmd_counts.get(cmd, 0) + 1
                elif not text.startswith("/"):
                    plain_count += 1
            else:
                if getattr(msg, "via_bot_id", None) or getattr(msg, "via_bot", None):
                    via_bot_count += 1
                is_vid, *_ = _extract_video_metadata(msg)
                if is_vid:
                    direct_file_count += 1
                buttons = getattr(msg, "buttons", None)
                entities = getattr(msg, "entities", None)
                if extract_tme_candidates(text, buttons=buttons, source_bot=bot_ref_str, entities=entities):
                    link_count += 1
                if buttons:
                    for row in buttons:
                        items = row if isinstance(row, (list, tuple)) else [row]
                        for btn in items:
                            if not getattr(btn, "url", None) and not (isinstance(btn, dict) and btn.get("url")):
                                callback_btn_count += 1

        inferred = "plain"
        if cmd_counts:
            best_cmd = max(
                cmd_counts.keys(),
                key=lambda c: (
                    cmd_counts[c],
                    -(_COMMAND_PRIORITY.index(c) if c in _COMMAND_PRIORITY else len(_COMMAND_PRIORITY)),
                ),
            )
            inferred = f"cmd:{best_cmd}"
        elif via_bot_count > 0 or (getattr(bot_peer, "inline_placeholder", None) and plain_count == 0 and link_count == 0 and direct_file_count == 0):
            inferred = "inline"
        elif callback_btn_count > 0 and link_count == 0 and direct_file_count == 0:
            inferred = "callback_click"

        if inferred != "plain":
            await self.set_bot_search_method(user_id, bot_ref_str, inferred, success=False)
            logger.info(
                "Inferred search method '%s' from history for bot=%s (cmds=%s, plain=%d, via_bot=%d, files=%d, links=%d, cb=%d)",
                inferred,
                bot_ref_str,
                cmd_counts,
                plain_count,
                via_bot_count,
                direct_file_count,
                link_count,
                callback_btn_count,
            )
        return inferred


    async def get_config(self, user_id: str = "default") -> Dict[str, Any]:
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            db.row_factory = sqlite3.Row
            cur = await db.execute(
                "SELECT * FROM show_discovery_config WHERE user_id = ?;",
                (user_id,),
            )
            row = await cur.fetchone()
        if not row:
            return {
                "user_id": user_id,
                "bot_ids": [],
                "bots_configured": False,
                "stale_days": DEFAULT_STALE_DAYS,
                "public_only": False,
                "paused_until": 0.0,
                "paused_reason": None,
                "updated_at": 0.0,
            }
        keys = row.keys()
        bot_ids = json.loads(row["bot_ids_json"] or "[]")
        bots_configured = (
            bool(row["bots_configured"])
            if "bots_configured" in keys
            else bool(bot_ids)
        )
        return {
            "user_id": row["user_id"],
            "bot_ids": bot_ids,
            "bots_configured": bots_configured,
            "stale_days": _clamp_stale_days(row["stale_days"]),
            "public_only": bool(row["public_only"]) if "public_only" in keys else False,
            "paused_until": float(row["paused_until"] or 0.0) if "paused_until" in keys else 0.0,
            "paused_reason": row["paused_reason"] if "paused_reason" in keys else None,
            "updated_at": float(row["updated_at"] or 0.0),
        }

    async def update_config(
        self,
        user_id: str = "default",
        bot_ids: Optional[Sequence[Union[str, int]]] = None,
        stale_days: Optional[int] = None,
        public_only: Optional[bool] = None,
        clear_pause: bool = False,
    ) -> Dict[str, Any]:
        current = await self.get_config(user_id=user_id)
        if bot_ids is not None:
            cleaned: List[str] = []
            seen: Set[str] = set()
            for b in bot_ids:
                s = str(b).strip()
                if not s:
                    continue
                if s.lower() not in seen:
                    seen.add(s.lower())
                    cleaned.append(s)
            new_bot_ids = cleaned
            new_bots_configured = True
        else:
            new_bot_ids = current["bot_ids"]
            new_bots_configured = bool(current.get("bots_configured", False))

        new_stale_days = (
            _clamp_stale_days(stale_days)
            if stale_days is not None
            else current["stale_days"]
        )
        new_public_only = (
            bool(public_only)
            if public_only is not None
            else bool(current.get("public_only", False))
        )
        new_paused_until = 0.0 if clear_pause else float(current.get("paused_until") or 0.0)
        new_paused_reason = None if clear_pause else current.get("paused_reason")
        now = time.time()
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            await db.execute(
                """
                INSERT INTO show_discovery_config (user_id, bot_ids_json, bots_configured, stale_days, public_only, paused_until, paused_reason, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(user_id) DO UPDATE SET
                    bot_ids_json = excluded.bot_ids_json,
                    bots_configured = excluded.bots_configured,
                    stale_days = excluded.stale_days,
                    public_only = excluded.public_only,
                    paused_until = excluded.paused_until,
                    paused_reason = excluded.paused_reason,
                    updated_at = excluded.updated_at;
                """,
                (
                    user_id,
                    json.dumps(new_bot_ids),
                    1 if new_bots_configured else 0,
                    new_stale_days,
                    1 if new_public_only else 0,
                    new_paused_until,
                    new_paused_reason,
                    now,
                ),
            )
            await db.commit()
        return {
            "user_id": user_id,
            "bot_ids": new_bot_ids,
            "bots_configured": new_bots_configured,
            "stale_days": new_stale_days,
            "public_only": new_public_only,
            "paused_until": new_paused_until,
            "paused_reason": new_paused_reason,
            "updated_at": now,
        }


    async def _set_pause(
        self,
        user_id: str,
        paused_until: float = 0.0,
        paused_reason: Optional[str] = None,
    ) -> None:
        current = await self.get_config(user_id=user_id)
        now = time.time()
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            await db.execute(
                """
                INSERT INTO show_discovery_config (user_id, bot_ids_json, bots_configured, stale_days, public_only, paused_until, paused_reason, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(user_id) DO UPDATE SET
                    paused_until = excluded.paused_until,
                    paused_reason = excluded.paused_reason,
                    updated_at = excluded.updated_at;
                """,
                (
                    user_id,
                    json.dumps(current["bot_ids"]),
                    1 if current.get("bots_configured") else 0,
                    current["stale_days"],
                    1 if current.get("public_only") else 0,
                    float(paused_until),
                    paused_reason,
                    now,
                ),
            )
            await db.commit()

    async def _record_action(self, user_id: str, action_type: str, rule_id: str = "") -> None:
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            await db.execute(
                """
                INSERT INTO show_discovery_actions (id, user_id, action_type, rule_id, created_at)
                VALUES (?, ?, ?, ?, ?);
                """,
                (uuid.uuid4().hex[:16], user_id, action_type, rule_id, time.time()),
            )
            await db.commit()

    async def _count_recent_actions(self, user_id: str, action_type: str, window_secs: float) -> int:
        cutoff = time.time() - window_secs
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            cur = await db.execute(
                """
                SELECT COUNT(*) FROM show_discovery_actions
                WHERE user_id = ? AND action_type = ? AND created_at >= ?;
                """,
                (user_id, action_type, cutoff),
            )
            row = await cur.fetchone()
        return int(row[0] or 0) if row else 0

    async def _is_candidate_recently_rejected(
        self,
        user_id: str,
        kind: str,
        value: str,
        ttl_days: int = DEFAULT_REJECTED_TTL_DAYS,
    ) -> bool:
        cutoff = time.time() - (ttl_days * 86400.0)
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            cur = await db.execute(
                """
                SELECT status, checked_at FROM show_discovery_seen_candidates
                WHERE user_id = ? AND kind = ? AND value = ?;
                """,
                (user_id, kind, value),
            )
            row = await cur.fetchone()
        if not row:
            return False
        status, checked_at = str(row[0]), float(row[1] or 0.0)
        return status.startswith("rejected") and checked_at >= cutoff

    async def _mark_seen_candidate(
        self,
        user_id: str,
        kind: str,
        value: str,
        status: str,
        reason: str = "",
    ) -> None:
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            await db.execute(
                """
                INSERT INTO show_discovery_seen_candidates (user_id, kind, value, status, reason, checked_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(user_id, kind, value) DO UPDATE SET
                    status = excluded.status,
                    reason = excluded.reason,
                    checked_at = excluded.checked_at;
                """,
                (user_id, kind, value, status, reason, time.time()),
            )
            await db.commit()


    async def list_bot_dialogs(self, client: Any, limit: int = 200) -> List[Dict[str, Any]]:
        """Auto-detect bot dialogs from the user's Telegram client."""
        if client is None or not hasattr(client, "iter_dialogs"):
            return []
        bots: List[Dict[str, Any]] = []
        async for dialog in client.iter_dialogs(limit=limit):
            entity = getattr(dialog, "entity", None)
            if not getattr(entity, "bot", False):
                continue
            if _is_skipped_bot_entity(entity, dialog):
                continue
            chat_id = str(getattr(dialog, "id", getattr(entity, "id", "")))
            username = getattr(entity, "username", None)
            title = (
                getattr(dialog, "name", None)
                or getattr(dialog, "title", None)
                or getattr(entity, "first_name", None)
                or username
                or chat_id
            )
            bots.append(
                {
                    "id": chat_id,
                    "username": username,
                    "title": str(title),
                    "is_search_bot": _matches_search_bot(str(title), username),
                }
            )
        return bots

    async def auto_configure_search_bots(
        self,
        client: Any,
        user_id: str = "default",
        limit: int = 200,
        bots: Optional[List[Dict[str, Any]]] = None,
    ) -> Dict[str, Any]:
        """Auto-configure bots whose name or username contains 'search' when no manual config exists.

        Never overwrites an explicit manual selection (including an explicit empty list).
        Stores auto-selected bot IDs with `bots_configured = 0` so future explicit saves take precedence.
        """
        current = await self.get_config(user_id=user_id)
        if current.get("bots_configured") or current.get("bot_ids"):
            return current
        if bots is None:
            if client is None or not hasattr(client, "iter_dialogs"):
                return current
            try:
                bots = await self.list_bot_dialogs(client=client, limit=limit)
            except Exception as exc:
                logger.warning("Failed to list bot dialogs for auto-configuration: %s", exc)
                return current

        matched_ids: List[str] = []
        seen: Set[str] = set()
        for bot in bots:
            title = str(bot.get("title") or "")
            username = bot.get("username")
            if not _matches_search_bot(title, username):
                continue
            bot_ref = str(bot.get("id") or username or "").strip()
            if not bot_ref:
                continue
            key = bot_ref.lower()
            if key not in seen:
                seen.add(key)
                matched_ids.append(bot_ref)

        if not matched_ids:
            logger.info("No Telegram bot dialogs matched 'search' for user_id=%s", user_id)
            return current

        now = time.time()
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            await db.execute(
                """
                INSERT INTO show_discovery_config (user_id, bot_ids_json, bots_configured, stale_days, public_only, paused_until, paused_reason, updated_at)
                VALUES (?, ?, 0, ?, ?, ?, ?, ?)
                ON CONFLICT(user_id) DO UPDATE SET
                    bot_ids_json = CASE
                        WHEN show_discovery_config.bots_configured = 0
                             AND TRIM(COALESCE(show_discovery_config.bot_ids_json, '[]')) IN ('', '[]')
                        THEN excluded.bot_ids_json
                        ELSE show_discovery_config.bot_ids_json
                    END,
                    updated_at = CASE
                        WHEN show_discovery_config.bots_configured = 0
                             AND TRIM(COALESCE(show_discovery_config.bot_ids_json, '[]')) IN ('', '[]')
                        THEN excluded.updated_at
                        ELSE show_discovery_config.updated_at
                    END;
                """,
                (
                    user_id,
                    json.dumps(matched_ids),
                    current["stale_days"],
                    1 if current.get("public_only") else 0,
                    float(current.get("paused_until") or 0.0),
                    current.get("paused_reason"),
                    now,
                ),
            )
            await db.commit()
        updated = await self.get_config(user_id=user_id)
        if updated.get("bot_ids") == matched_ids and not updated.get("bots_configured"):
            logger.info(
                "Auto-configured %d 'search' bot(s) for user_id=%s: %s",
                len(matched_ids),
                user_id,
                ", ".join(matched_ids),
            )
        return updated


    async def _append_log(
        self,
        rule_id: str,
        user_id: str,
        action: str,
        detail: str = "",
        bot_ref: str = "",
        candidate: str = "",
        candidate_kind: str = "",
        resolution: int = 0,
        match_count: int = 0,
    ) -> None:
        now = time.time()
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            await db.execute(
                """
                INSERT INTO show_discovery_logs
                (id, rule_id, user_id, bot_ref, candidate, candidate_kind, action, detail, resolution, match_count, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?);
                """,
                (
                    uuid.uuid4().hex[:16],
                    rule_id,
                    user_id,
                    bot_ref,
                    candidate,
                    candidate_kind,
                    action,
                    detail,
                    int(resolution or 0),
                    int(match_count or 0),
                    now,
                ),
            )
            await db.commit()

    async def _upsert_state(
        self,
        rule_id: str,
        user_id: str,
        status: str,
        last_discovered_at: Optional[float] = None,
        last_reason: str = "",
        joined_count: int = 0,
        best_resolution: int = 0,
        target_quality: int = DEFAULT_TARGET_QUALITY,
        met_target_quality: bool = False,
        joined_chats: Optional[List[Dict[str, Any]]] = None,
        last_error: Optional[str] = None,
    ) -> None:
        now = time.time()
        existing = await self.get_rule_status(rule_id=rule_id, user_id=user_id, include_logs=False)
        disc_at = (
            float(last_discovered_at)
            if last_discovered_at is not None
            else float(existing.get("last_discovered_at") or 0.0)
        )
        chats_json = json.dumps(joined_chats if joined_chats is not None else existing.get("joined_chats", []))
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            await db.execute(
                """
                INSERT INTO show_discovery_state (
                    rule_id, user_id, status, last_discovered_at, last_reason,
                    joined_count, best_resolution, target_quality, met_target_quality,
                    joined_chats_json, last_error, updated_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(rule_id, user_id) DO UPDATE SET
                    status = excluded.status,
                    last_discovered_at = excluded.last_discovered_at,
                    last_reason = excluded.last_reason,
                    joined_count = excluded.joined_count,
                    best_resolution = excluded.best_resolution,
                    target_quality = excluded.target_quality,
                    met_target_quality = excluded.met_target_quality,
                    joined_chats_json = excluded.joined_chats_json,
                    last_error = excluded.last_error,
                    updated_at = excluded.updated_at;
                """,
                (
                    rule_id,
                    user_id,
                    status,
                    disc_at,
                    last_reason,
                    int(joined_count),
                    int(best_resolution),
                    int(target_quality),
                    1 if met_target_quality else 0,
                    chats_json,
                    last_error,
                    now,
                ),
            )
            await db.commit()

    async def get_rule_status(
        self,
        rule_id: str,
        user_id: str = "default",
        include_logs: bool = True,
        log_limit: int = 50,
    ) -> Dict[str, Any]:
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            db.row_factory = sqlite3.Row
            cur = await db.execute(
                "SELECT * FROM show_discovery_state WHERE rule_id = ? AND user_id = ?;",
                (rule_id, user_id),
            )
            row = await cur.fetchone()
            logs: List[Dict[str, Any]] = []
            if include_logs:
                lcur = await db.execute(
                    """
                    SELECT * FROM show_discovery_logs
                    WHERE rule_id = ? AND user_id = ?
                    ORDER BY created_at DESC LIMIT ?;
                    """,
                    (rule_id, user_id, max(1, min(int(log_limit), 200))),
                )
                lrows = await lcur.fetchall()
                logs = [
                    {
                        "id": lr["id"],
                        "bot_ref": lr["bot_ref"],
                        "candidate": lr["candidate"],
                        "candidate_kind": lr["candidate_kind"],
                        "action": lr["action"],
                        "detail": lr["detail"],
                        "resolution": int(lr["resolution"] or 0),
                        "match_count": int(lr["match_count"] or 0),
                        "created_at": float(lr["created_at"] or 0.0),
                    }
                    for lr in lrows
                ]

        if not row:
            result: Dict[str, Any] = {
                "rule_id": rule_id,
                "user_id": user_id,
                "status": "idle",
                "last_discovered_at": 0.0,
                "last_reason": "",
                "joined_count": 0,
                "best_resolution": 0,
                "target_quality": DEFAULT_TARGET_QUALITY,
                "met_target_quality": False,
                "joined_chats": [],
                "last_error": None,
                "updated_at": 0.0,
            }
        else:
            result = {
                "rule_id": row["rule_id"],
                "user_id": row["user_id"],
                "status": row["status"],
                "last_discovered_at": float(row["last_discovered_at"] or 0.0),
                "last_reason": row["last_reason"] or "",
                "joined_count": int(row["joined_count"] or 0),
                "best_resolution": int(row["best_resolution"] or 0),
                "target_quality": int(row["target_quality"] or DEFAULT_TARGET_QUALITY),
                "met_target_quality": bool(row["met_target_quality"]),
                "joined_chats": json.loads(row["joined_chats_json"] or "[]"),
                "last_error": row["last_error"],
                "updated_at": float(row["updated_at"] or 0.0),
            }
        if include_logs:
            result["logs"] = logs
        return result


    async def _collect_bot_replies(
        self,
        client: Any,
        bot_peer: Any,
        sent_msg_id: int,
        wait_secs: float = DEFAULT_REPLY_WAIT_SECS,
        poll_interval: float = 1.0,
    ) -> List[Any]:
        """Poll recent messages from a bot after `sent_msg_id` for up to `wait_secs`.

        Waits past instant placeholder replies (e.g. 'Searching...', 'Please wait')
        so edited or follow-up results can arrive before returning.
        """
        deadline = time.monotonic() + max(0.0, float(wait_secs))
        replies_by_id: Dict[int, Any] = {}
        while True:
            try:
                async for msg in client.iter_messages(bot_peer, limit=15, min_id=sent_msg_id):
                    mid = int(getattr(msg, "id", 0) or 0)
                    if mid <= sent_msg_id:
                        continue
                    if getattr(msg, "out", False):
                        continue
                    replies_by_id[mid] = msg
            except Exception as exc:
                logger.debug("Error polling replies from bot %s: %s", bot_peer, exc)
                break

            if replies_by_id:
                has_non_placeholder = any(not _is_placeholder_reply(m) for m in replies_by_id.values())
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                if has_non_placeholder:
                    # Wait one short interval to catch burst follow-up messages or quick edits.
                    await asyncio.sleep(min(poll_interval, remaining))
                    try:
                        async for msg in client.iter_messages(bot_peer, limit=15, min_id=sent_msg_id):
                            mid = int(getattr(msg, "id", 0) or 0)
                            if mid > sent_msg_id and not getattr(msg, "out", False):
                                replies_by_id[mid] = msg
                    except Exception:
                        pass
                    break
                # Only placeholder messages so far: keep polling until deadline.
                await asyncio.sleep(min(poll_interval, remaining))
                continue

            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            await asyncio.sleep(min(poll_interval, remaining))

        return list(replies_by_id.values())

    async def _resolve_bot_peer(self, client: Any, bot_ref: str) -> Any:
        ref: Union[int, str] = bot_ref
        if isinstance(bot_ref, str) and re.fullmatch(r"-?\d+", bot_ref.strip()):
            ref = int(bot_ref.strip())
        if hasattr(client, "get_entity"):
            return await _with_rpc_timeout(client.get_entity(ref))
        return ref

    async def _extract_candidates_from_replies(
        self,
        replies: Sequence[Any],
        source_bot: str,
        bot_usernames: Set[str],
    ) -> List[DiscoveryCandidate]:
        """Extract deduplicated t.me candidates from replies, excluding self-bot links."""
        cands: List[DiscoveryCandidate] = []
        seen: Set[Tuple[str, str]] = set()
        for reply in replies:
            text = getattr(reply, "raw_text", None) or getattr(reply, "message", None) or ""
            buttons = getattr(reply, "buttons", None)
            entities = getattr(reply, "entities", None)
            for cand in extract_tme_candidates(
                text,
                buttons=buttons,
                source_bot=source_bot,
                entities=entities,
            ):
                if _is_self_bot_candidate(cand, bot_usernames):
                    continue
                key = (cand.kind, cand.value)
                if key not in seen:
                    seen.add(key)
                    cands.append(cand)
        return cands

    async def _try_inline_query_search(
        self,
        client: Any,
        bot_peer: Any,
        query: str,
        bot_ref: str,
        rule_title: str,
        aliases: List[str],
        bot_usernames: Set[str],
    ) -> Tuple[List[DiscoveryCandidate], int, int, Optional[Dict[str, Any]], int]:
        """Query a bot via Telegram inline mode safely with timeout.

        Returns `(candidates, direct_hit_count, direct_best_res, direct_sample, result_count)`.
        """
        if not hasattr(client, "inline_query"):
            return [], 0, 0, None, 0
        try:
            inline_results = await _with_rpc_timeout(client.inline_query(bot_peer, query))
        except Exception as exc:
            logger.debug("Inline query failed for bot %s: %s", bot_ref, exc)
            return [], 0, 0, None, 0

        items = list(inline_results or [])
        synthetic_msgs: List[Any] = []
        cands: List[DiscoveryCandidate] = []
        seen: Set[Tuple[str, str]] = set()

        for res in items:
            msg_obj = getattr(res, "message", None)
            parts: List[str] = []
            for attr in ("title", "description", "url"):
                val = getattr(res, attr, None)
                if val:
                    parts.append(str(val))
            msg_text = ""
            msg_entities = None
            if msg_obj is not None:
                if isinstance(msg_obj, str):
                    msg_text = msg_obj
                else:
                    msg_text = getattr(msg_obj, "message", None) or getattr(msg_obj, "raw_text", None) or ""
                    msg_entities = getattr(msg_obj, "entities", None)
            if msg_text:
                parts.append(msg_text)
            blob = "\n".join(parts)
            buttons = getattr(res, "buttons", None)
            for cand in extract_tme_candidates(
                blob,
                buttons=buttons,
                source_bot=bot_ref,
                entities=msg_entities,
            ):
                if _is_self_bot_candidate(cand, bot_usernames):
                    continue
                key = (cand.kind, cand.value)
                if key not in seen:
                    seen.add(key)
                    cands.append(cand)
            if getattr(res, "document", None) or getattr(res, "video", None):
                synthetic_msgs.append(res)

        direct_count, direct_res, direct_sample = _inspect_messages_for_show(
            synthetic_msgs,
            rule_title,
            aliases,
        )
        return cands, direct_count, direct_res, direct_sample, len(items)

    async def _extract_chat_from_import_result(self, result: Any) -> Any:
        chats = getattr(result, "chats", None) or []
        if chats:
            return chats[0]
        return result

    async def discover_for_rule(
        self,
        rule: Dict[str, Any],
        client: Any,
        user_id: str = "default",
        reason: str = "manual",
        reply_wait_secs: float = DEFAULT_REPLY_WAIT_SECS,
        max_joined: int = DEFAULT_MAX_JOINED_CHATS,
        inspect_limit: int = DEFAULT_INSPECT_LIMIT,
        max_joins_per_day: int = DEFAULT_MAX_JOINS_PER_DAY,
        max_joins_per_hour: int = DEFAULT_MAX_JOINS_PER_HOUR,
        max_leaves_per_day: int = DEFAULT_MAX_LEAVES_PER_DAY,
        max_private_trials: int = DEFAULT_MAX_PRIVATE_TRIALS,
    ) -> Dict[str, Any]:
        """Run serial, rate-limited bot-based discovery and conditional auto-join for one rule."""
        async with self._serial_lock:
            return await self._discover_for_rule_locked(
                rule=rule,
                client=client,
                user_id=user_id,
                reason=reason,
                reply_wait_secs=reply_wait_secs,
                max_joined=max_joined,
                inspect_limit=inspect_limit,
                max_joins_per_day=max_joins_per_day,
                max_joins_per_hour=max_joins_per_hour,
                max_leaves_per_day=max_leaves_per_day,
                max_private_trials=max_private_trials,
            )

    async def _discover_for_rule_locked(
        self,
        rule: Dict[str, Any],
        client: Any,
        user_id: str = "default",
        reason: str = "manual",
        reply_wait_secs: float = DEFAULT_REPLY_WAIT_SECS,
        max_joined: int = DEFAULT_MAX_JOINED_CHATS,
        inspect_limit: int = DEFAULT_INSPECT_LIMIT,
        max_joins_per_day: int = DEFAULT_MAX_JOINS_PER_DAY,
        max_joins_per_hour: int = DEFAULT_MAX_JOINS_PER_HOUR,
        max_leaves_per_day: int = DEFAULT_MAX_LEAVES_PER_DAY,
        max_private_trials: int = DEFAULT_MAX_PRIVATE_TRIALS,
    ) -> Dict[str, Any]:
        rule_id = str(rule["id"])
        rule_title = str(rule["title"])
        aliases = list(rule.get("aliases") or [])
        rule_meta = dict(rule)
        if (
            os.environ.get("TG_TEST_MODE") != "1"
            and (not rule_meta.get("language") or not rule_meta.get("web_status"))
        ):
            try:
                web_meta = await lookup_show_metadata(rule_title)
                if web_meta:
                    for key_name in (
                        "poster_url",
                        "overview",
                        "web_status",
                        "web_seasons",
                        "web_latest_season",
                        "web_latest_episode",
                        "language",
                        "genres",
                        "premiered",
                        "year",
                    ):
                        if not rule_meta.get(key_name) and web_meta.get(key_name) is not None:
                            rule_meta[key_name] = web_meta[key_name]
            except Exception as meta_exc:
                logger.debug("Discovery web metadata lookup skipped for %r: %s", rule_title, meta_exc)
        match_profile = build_file_match_profile(rule_meta)
        search_queries = build_show_search_queries(rule_meta, max_queries=2)
        primary_query = search_queries[0] if search_queries else rule_title
        rule_language = match_profile.get("language")
        rule_last_season = int(rule.get("last_season") or 0)
        rule_last_episode = int(rule.get("last_episode") or 0)
        rule_ended_seasons = list(rule.get("ended_seasons") or [])
        target_quality = _target_quality_for_rule(rule)
        key = (user_id, rule_id)

        if key in self._running_rules:
            return {
                "rule_id": rule_id,
                "status": "already_running",
                "joined_count": 0,
                "best_resolution": 0,
                "target_quality": target_quality,
                "met_target_quality": False,
                "joined_chats": [],
            }

        config = await self.get_config(user_id=user_id)
        bot_ids: List[str] = list(config.get("bot_ids") or [])
        public_only: bool = bool(config.get("public_only", False))
        paused_until = float(config.get("paused_until") or 0.0)
        paused_reason = config.get("paused_reason")
        now = time.time()

        if paused_reason and paused_until <= 0.0:
            msg = f"Discovery paused: {paused_reason}"
            await self._upsert_state(
                rule_id=rule_id,
                user_id=user_id,
                status="paused",
                last_reason=reason,
                target_quality=target_quality,
                last_error=msg,
            )
            await self._append_log(rule_id, user_id, "paused", detail=msg)
            return await self.get_rule_status(rule_id=rule_id, user_id=user_id)

        if paused_until > now:
            rem = int(paused_until - now)
            msg = f"Discovery paused for {rem}s ({paused_reason or 'flood_wait'})"
            await self._upsert_state(
                rule_id=rule_id,
                user_id=user_id,
                status="paused",
                last_reason=reason,
                target_quality=target_quality,
                last_error=msg,
            )
            await self._append_log(rule_id, user_id, "paused", detail=msg)
            return await self.get_rule_status(rule_id=rule_id, user_id=user_id)

        if client is None:
            await self._upsert_state(
                rule_id=rule_id,
                user_id=user_id,
                status="skipped",
                last_reason=reason,
                target_quality=target_quality,
                last_error="Telegram client is not connected",
            )
            await self._append_log(rule_id, user_id, "skipped", detail="Telegram client is not connected")
            logger.info("Discovery skipped for rule=%s (%s): Telegram client not connected", rule_id, rule_title)
            return await self.get_rule_status(rule_id=rule_id, user_id=user_id)

        if not bot_ids and not config.get("bots_configured"):
            config = await self.auto_configure_search_bots(client=client, user_id=user_id)
            bot_ids = list(config.get("bot_ids") or [])
            if bot_ids:
                await self._append_log(
                    rule_id,
                    user_id,
                    "auto_configured_bots",
                    detail=f"Auto-configured {len(bot_ids)} 'search' bot(s): {', '.join(bot_ids)}",
                )

        if not bot_ids:
            err_msg = (
                "No search bots configured (manual selection is empty)"
                if config.get("bots_configured")
                else "No search bots configured and no matching 'search' bots found in Telegram dialogs"
            )
            await self._upsert_state(
                rule_id=rule_id,
                user_id=user_id,
                status="skipped",
                last_reason=reason,
                target_quality=target_quality,
                last_error=err_msg,
            )
            await self._append_log(rule_id, user_id, "skipped", detail=err_msg)
            logger.info("Discovery skipped for rule=%s (%s): %s", rule_id, rule_title, err_msg)
            return await self.get_rule_status(rule_id=rule_id, user_id=user_id)

        existing_state = await self.get_rule_status(rule_id=rule_id, user_id=user_id, include_logs=False)
        existing_joined_chats: List[Dict[str, Any]] = list(existing_state.get("joined_chats") or [])
        existing_best_resolution = int(existing_state.get("best_resolution") or 0)

        self._running_rules.add(key)
        joined_chats: List[Dict[str, Any]] = []
        best_resolution = 0
        met_target = False
        seen_candidates: Set[Tuple[str, str]] = set()
        last_error: Optional[str] = None
        private_trials_used = 0
        circuit_tripped = False
        bot_queries_sent = 0
        invite_checks_done = 0
        joins_done_this_run = 0
        direct_hits_total = 0

        await self._upsert_state(
            rule_id=rule_id,
            user_id=user_id,
            status="running",
            last_reason=reason,
            joined_count=len(existing_joined_chats),
            best_resolution=existing_best_resolution,
            target_quality=target_quality,
            joined_chats=existing_joined_chats,
            last_error=None,
        )
        await self._append_log(
            rule_id,
            user_id,
            "started",
            detail=f"reason={reason}, target_quality={target_quality}p, bots={len(bot_ids)}, public_only={public_only}",
        )
        logger.info(
            "Discovery started rule=%s title='%s' reason=%s target=%sp bots=%d public_only=%s",
            rule_id,
            rule_title,
            reason,
            target_quality,
            len(bot_ids),
            public_only,
        )

        fatal_errors = tuple(
            cls
            for cls in (
                getattr(telethon_errors, "PeerFloodError", None),
                getattr(telethon_errors, "UserRestrictedError", None),
                getattr(telethon_errors, "ChannelsTooMuchError", None),
            )
            if cls is not None
        )
        flood_wait_cls = getattr(telethon_errors, "FloodWaitError", None)

        async def _handle_safety_error(exc: Exception, bot_ref: str = "", cand_url: str = "") -> bool:
            """Return True if the circuit breaker tripped and the queue must stop."""
            nonlocal last_error, circuit_tripped
            if flood_wait_cls is not None and isinstance(exc, flood_wait_cls):
                wait_s = float(getattr(exc, "seconds", 60) or 60)
                buf_s = random.uniform(*FLOOD_WAIT_BUFFER_RANGE) if self.delay_scale > 0 else 0.0
                until = time.time() + wait_s + buf_s
                msg = f"FloodWaitError({int(wait_s)}s) - pausing queue until +{int(wait_s + buf_s)}s"
                last_error = msg
                circuit_tripped = True
                await self._set_pause(user_id=user_id, paused_until=until, paused_reason="flood_wait")
                await self._append_log(rule_id, user_id, "flood_wait_pause", detail=msg, bot_ref=bot_ref, candidate=cand_url)
                return True
            if fatal_errors and isinstance(exc, fatal_errors):
                err_name = type(exc).__name__
                msg = f"{err_name}: auto-discovery paused"
                last_error = msg
                circuit_tripped = True
                await self._set_pause(user_id=user_id, paused_until=0.0, paused_reason=err_name)
                await self._append_log(rule_id, user_id, "circuit_breaker_pause", detail=msg, bot_ref=bot_ref, candidate=cand_url)
                return True
            return False

        try:
            for bot_ref in bot_ids:
                if circuit_tripped or met_target or len(joined_chats) >= max_joined:
                    break
                if bot_queries_sent > 0:
                    await self._jitter_sleep(*BOT_DELAY_RANGE)

                bot_ref_str = str(bot_ref)
                learned_method = await self.get_bot_search_method(user_id, bot_ref_str)
                active_method = learned_method
                replies: List[Any] = []
                candidates: List[DiscoveryCandidate] = []
                direct_count = 0
                direct_res = 0
                direct_sample: Optional[Dict[str, Any]] = None
                bot_id_str = ""
                bot_usernames: Set[str] = set()
                if not re.fullmatch(r"-?\d+", bot_ref_str.strip()):
                    bot_usernames.add(_normalize_username(bot_ref_str))
                else:
                    bot_id_str = bot_ref_str.strip()

                try:
                    bot_peer = await self._resolve_bot_peer(client, bot_ref_str)
                    peer_id = getattr(bot_peer, "id", None)
                    if peer_id is not None:
                        bot_id_str = str(peer_id)
                    peer_username = _normalize_username(getattr(bot_peer, "username", None))
                    if peer_username:
                        bot_usernames.add(peer_username)

                    # 0. If no learned method yet, infer from recent read-only chat history once.
                    if learned_method == "plain" and (user_id, bot_ref_str) not in self._history_checked_bots:
                        inferred_method = await self.infer_bot_search_method_from_history(
                            client=client,
                            user_id=user_id,
                            bot_ref=bot_ref_str,
                            bot_peer=bot_peer,
                            limit=30,
                        )
                        if inferred_method != "plain":
                            learned_method = inferred_method
                            active_method = inferred_method
                            await self._append_log(
                                rule_id,
                                user_id,
                                "bot_method_inferred",
                                detail=f"Inferred {inferred_method} from chat history for bot {bot_ref_str}",
                                bot_ref=bot_ref_str,
                            )

                    # 1. If bot learned inline mode, try inline query first.
                    inline_attempted = False
                    if learned_method == "inline" and hasattr(client, "inline_query"):
                        inline_attempted = True
                        bot_queries_sent += 1
                        (
                            candidates,
                            direct_count,
                            direct_res,
                            direct_sample,
                            inline_cnt,
                        ) = await self._try_inline_query_search(
                            client,
                            bot_peer,
                            rule_title,
                            bot_ref_str,
                            rule_title,
                            aliases,
                            bot_usernames,
                        )
                        await self._append_log(
                            rule_id,
                            user_id,
                            "bot_queried",
                            detail=f"inline '{rule_title}' (results={inline_cnt})",
                            bot_ref=bot_ref_str,
                        )

                    # 2. Send query via learned text/command method if inline didn't satisfy.
                    if not candidates and direct_count == 0:
                        send_method = "plain" if learned_method in ("inline", "callback_click") else learned_method
                        query_text = _build_query_text(send_method, primary_query)
                        active_method = send_method
                        sent = await _with_rpc_timeout(client.send_message(bot_peer, query_text))
                        bot_queries_sent += 1
                        sent_id = int(getattr(sent, "id", 0) or 0)
                        await self._append_log(
                            rule_id,
                            user_id,
                            "bot_queried",
                            detail=f"Sent '{query_text}' (method={send_method})",
                            bot_ref=bot_ref_str,
                        )
                        logger.info(
                            "Bot query rule=%s bot=%s method=%s text='%s'",
                            rule_id,
                            bot_ref_str,
                            send_method,
                            query_text,
                        )
                        replies = await self._collect_bot_replies(
                            client,
                            bot_peer,
                            sent_id,
                            wait_secs=reply_wait_secs,
                        )
                        candidates = await self._extract_candidates_from_replies(
                            replies,
                            source_bot=bot_ref_str,
                            bot_usernames=bot_usernames,
                        )
                        direct_count, direct_res, direct_sample = _inspect_messages_for_show(
                            replies,
                            rule_title,
                            aliases,
                            last_season=rule_last_season,
                            last_episode=rule_last_episode,
                            ended_seasons=rule_ended_seasons,
                            rule_language=rule_language,
                            match_profile=match_profile,
                        )

                        # 2b. If primary query returned nothing and web metadata yielded a distinct smart query, try it once.
                        if not candidates and direct_count == 0 and len(search_queries) > 1:
                            alt_query_text = _build_query_text(send_method, search_queries[1])
                            sent_alt = await _with_rpc_timeout(client.send_message(bot_peer, alt_query_text))
                            bot_queries_sent += 1
                            sent_alt_id = int(getattr(sent_alt, "id", 0) or 0)
                            await self._append_log(
                                rule_id,
                                user_id,
                                "bot_queried_alt",
                                detail=f"Sent smart fallback '{alt_query_text}' (method={send_method})",
                                bot_ref=bot_ref_str,
                            )
                            alt_replies = await self._collect_bot_replies(
                                client,
                                bot_peer,
                                sent_alt_id,
                                wait_secs=reply_wait_secs,
                            )
                            alt_cands = await self._extract_candidates_from_replies(
                                alt_replies,
                                source_bot=bot_ref_str,
                                bot_usernames=bot_usernames,
                            )
                            alt_dcount, alt_dres, alt_dsample = _inspect_messages_for_show(
                                alt_replies,
                                rule_title,
                                aliases,
                                last_season=rule_last_season,
                                last_episode=rule_last_episode,
                                ended_seasons=rule_ended_seasons,
                                rule_language=rule_language,
                                match_profile=match_profile,
                            )
                            if alt_cands or alt_dcount > 0:
                                replies = alt_replies
                                sent_id = sent_alt_id
                                candidates = alt_cands
                                direct_count, direct_res, direct_sample = alt_dcount, alt_dres, alt_dsample

                        # 3. Inspect reply inline buttons for a clickable query/search callback button once.
                        if not candidates and direct_count == 0 and replies:
                            cb_btn = _find_best_callback_button(replies, rule_title, aliases)
                            if cb_btn is not None:
                                try:
                                    await _with_rpc_timeout(cb_btn.click())
                                    cb_replies = await self._collect_bot_replies(
                                        client,
                                        bot_peer,
                                        sent_id,
                                        wait_secs=reply_wait_secs,
                                    )
                                    if cb_replies:
                                        replies = cb_replies
                                    cb_cands = await self._extract_candidates_from_replies(
                                        replies,
                                        source_bot=bot_ref_str,
                                        bot_usernames=bot_usernames,
                                    )
                                    cb_dcount, cb_dres, cb_dsample = _inspect_messages_for_show(
                                        replies,
                                        rule_title,
                                        aliases,
                                        last_season=rule_last_season,
                                        last_episode=rule_last_episode,
                                        ended_seasons=rule_ended_seasons,
                                    )
                                    if cb_cands or cb_dcount > 0:
                                        candidates = cb_cands
                                        direct_count, direct_res, direct_sample = cb_dcount, cb_dres, cb_dsample
                                        active_method = "callback_click"
                                        await self.set_bot_search_method(user_id, bot_ref_str, "callback_click")
                                        await self._append_log(
                                            rule_id,
                                            user_id,
                                            "bot_method_learned",
                                            detail=f"Learned callback_click for bot {bot_ref_str}",
                                            bot_ref=bot_ref_str,
                                        )
                                except Exception as cb_exc:
                                    logger.debug("Callback button click failed for bot %s: %s", bot_ref_str, cb_exc)

                        # 4. If plain text returned a usage/help hint with a command, retry with `<cmd> <query>`.
                        if not candidates and direct_count == 0 and replies:
                            cmd_hint = _extract_command_hint(replies)
                            cmd_method = f"cmd:{cmd_hint}" if cmd_hint else ""
                            if cmd_hint and cmd_method != send_method:
                                cmd_query = _build_query_text(cmd_method, rule_title)
                                sent_cmd = await _with_rpc_timeout(client.send_message(bot_peer, cmd_query))
                                bot_queries_sent += 1
                                sent_cmd_id = int(getattr(sent_cmd, "id", 0) or 0)
                                await self._append_log(
                                    rule_id,
                                    user_id,
                                    "bot_retry_command",
                                    detail=f"Retried with '{cmd_query}'",
                                    bot_ref=bot_ref_str,
                                )
                                cmd_replies = await self._collect_bot_replies(
                                    client,
                                    bot_peer,
                                    sent_cmd_id,
                                    wait_secs=reply_wait_secs,
                                )
                                cmd_cands = await self._extract_candidates_from_replies(
                                    cmd_replies,
                                    source_bot=bot_ref_str,
                                    bot_usernames=bot_usernames,
                                )
                                cmd_dcount, cmd_dres, cmd_dsample = _inspect_messages_for_show(
                                    cmd_replies,
                                    rule_title,
                                    aliases,
                                    last_season=rule_last_season,
                                    last_episode=rule_last_episode,
                                    ended_seasons=rule_ended_seasons,
                                )
                                if cmd_cands or cmd_dcount > 0:
                                    replies = cmd_replies
                                    candidates = cmd_cands
                                    direct_count, direct_res, direct_sample = cmd_dcount, cmd_dres, cmd_dsample
                                    active_method = cmd_method
                                    await self.set_bot_search_method(user_id, bot_ref_str, cmd_method)
                                    await self._append_log(
                                        rule_id,
                                        user_id,
                                        "bot_method_learned",
                                        detail=f"Learned {cmd_method} for bot {bot_ref_str}",
                                        bot_ref=bot_ref_str,
                                    )
                                    logger.info(
                                        "Learned search method %s for bot=%s (rule=%s)",
                                        cmd_method,
                                        bot_ref_str,
                                        rule_id,
                                    )

                    # 5. Fallback to inline query if bot has inline_placeholder or plain/command yielded nothing.
                    if not candidates and direct_count == 0 and not inline_attempted and hasattr(client, "inline_query"):
                        has_inline = bool(getattr(bot_peer, "inline_placeholder", None))
                        if has_inline or not candidates:
                            (
                                inl_cands,
                                inl_dcount,
                                inl_dres,
                                inl_dsample,
                                _inl_cnt,
                            ) = await self._try_inline_query_search(
                                client,
                                bot_peer,
                                rule_title,
                                bot_ref_str,
                                rule_title,
                                aliases,
                                bot_usernames,
                            )
                            if inl_cands or inl_dcount > 0:
                                candidates = inl_cands
                                direct_count, direct_res, direct_sample = inl_dcount, inl_dres, inl_dsample
                                active_method = "inline"
                                await self.set_bot_search_method(user_id, bot_ref_str, "inline")
                                await self._append_log(
                                    rule_id,
                                    user_id,
                                    "bot_method_learned",
                                    detail=f"Learned inline mode for bot {bot_ref_str}",
                                    bot_ref=bot_ref_str,
                                )
                                logger.info(
                                    "Learned search method inline for bot=%s (rule=%s)",
                                    bot_ref_str,
                                    rule_id,
                                )
                except Exception as exc:
                    if await _handle_safety_error(exc, bot_ref=bot_ref_str):
                        break
                    last_error = str(exc)
                    await self._append_log(
                        rule_id,
                        user_id,
                        "bot_error",
                        detail=str(exc),
                        bot_ref=bot_ref_str,
                    )
                    logger.info("Bot error rule=%s bot=%s err=%s", rule_id, bot_ref_str, exc)
                    continue

                if direct_count > 0:
                    direct_hits_total += direct_count
                    if direct_res > best_resolution:
                        best_resolution = direct_res
                    if direct_res >= target_quality:
                        met_target = True
                    sample_name = (direct_sample or {}).get("filename") or ""
                    await self._append_log(
                        rule_id,
                        user_id,
                        "direct_file_hit",
                        detail=f"Found {direct_count} matching file(s) directly in bot chat (method={active_method}, sample={sample_name})",
                        bot_ref=bot_ref_str,
                        resolution=direct_res,
                        match_count=direct_count,
                    )
                    logger.info(
                        "Direct file hit rule=%s bot=%s method=%s matches=%d best=%sp",
                        rule_id,
                        bot_ref_str,
                        active_method,
                        direct_count,
                        direct_res,
                    )
                    if active_method == learned_method:
                        await self.set_bot_search_method(user_id, bot_ref_str, active_method, success=True)

                if not candidates and direct_count == 0 and replies:
                    chat_name_cands = _extract_chat_name_candidates(replies, source_bot=bot_ref_str)
                    if chat_name_cands:
                        candidates.extend(chat_name_cands)
                        await self._append_log(
                            rule_id,
                            user_id,
                            "bot_chat_names_extracted",
                            detail=f"Extracted {len(chat_name_cands)} chat name candidate(s): {', '.join(c.value for c in chat_name_cands)}",
                            bot_ref=bot_ref_str,
                        )
                        logger.info(
                            "Chat name candidates rule=%s bot=%s count=%d",
                            rule_id,
                            bot_ref_str,
                            len(chat_name_cands),
                        )

                if not candidates:
                    if direct_count == 0:
                        await self._append_log(
                            rule_id,
                            user_id,
                            "bot_no_links",
                            detail=f"replies={len(replies)}, method={active_method}",
                            bot_ref=bot_ref_str,
                        )
                    continue

                if active_method == learned_method:
                    await self.set_bot_search_method(user_id, bot_ref_str, active_method, success=True)

                candidates.sort(
                    key=lambda c: 0 if c.kind == "public_username" else (1 if c.kind == "private_invite" else 2)
                )
                logger.info(
                    "Bot candidates rule=%s bot=%s method=%s count=%d",
                    rule_id,
                    bot_ref_str,
                    active_method,
                    len(candidates),
                )

                for cand in candidates:
                    if circuit_tripped or met_target or len(joined_chats) >= max_joined:
                        break
                    ckey = (cand.kind, cand.value)
                    if ckey in seen_candidates:
                        continue
                    seen_candidates.add(ckey)

                    if await self._is_candidate_recently_rejected(user_id, cand.kind, cand.value):
                        await self._append_log(
                            rule_id,
                            user_id,
                            "skipped_recently_rejected",
                            detail=f"Rejected within last {DEFAULT_REJECTED_TTL_DAYS}d",
                            bot_ref=str(bot_ref),
                            candidate=cand.raw_url,
                            candidate_kind=cand.kind,
                        )
                        continue

                    if cand.kind in ("public_username", "chat_name"):
                        mismatch = _has_foreign_region_mismatch(
                            cand.value,
                            rule_title,
                            aliases,
                            rule_language,
                        )
                        if mismatch:
                            await self._mark_seen_candidate(
                                user_id,
                                cand.kind,
                                cand.value,
                                "rejected_region_mismatch",
                                f"mismatched marker '{mismatch}'",
                            )
                            await self._append_log(
                                rule_id,
                                user_id,
                                "skipped_region_mismatch",
                                detail=f"Skipped '{cand.raw_url}' (region/language mismatch: '{mismatch}')",
                                bot_ref=str(bot_ref),
                                candidate=cand.raw_url,
                                candidate_kind=cand.kind,
                            )
                            logger.info(
                                "Skipped mismatched candidate rule=%s cand=%s marker=%s",
                                rule_id,
                                cand.raw_url,
                                mismatch,
                            )
                            continue

                    if cand.kind == "private_invite":
                        if public_only:
                            await self._append_log(
                                rule_id,
                                user_id,
                                "skipped_public_only",
                                detail="public_only enabled; skipping private invite",
                                bot_ref=str(bot_ref),
                                candidate=cand.raw_url,
                                candidate_kind=cand.kind,
                            )
                            continue
                        if private_trials_used >= max_private_trials:
                            await self._append_log(
                                rule_id,
                                user_id,
                                "skipped_private_cap",
                                detail=f"Reached private trial cap ({max_private_trials}/run)",
                                bot_ref=str(bot_ref),
                                candidate=cand.raw_url,
                                candidate_kind=cand.kind,
                            )
                            continue

                    try:
                        joins_day = await self._count_recent_actions(user_id, "join", 86400.0)
                        joins_hour = await self._count_recent_actions(user_id, "join", 3600.0)
                        if joins_day >= max_joins_per_day or joins_hour >= max_joins_per_hour:
                            await self._append_log(
                                rule_id,
                                user_id,
                                "join_budget_reached",
                                detail=f"day={joins_day}/{max_joins_per_day}, hour={joins_hour}/{max_joins_per_hour}",
                                bot_ref=str(bot_ref),
                                candidate=cand.raw_url,
                                candidate_kind=cand.kind,
                            )
                            break

                        if cand.kind == "private_invite":
                            if invite_checks_done > 0:
                                await self._jitter_sleep(*CHECK_INVITE_DELAY_RANGE)
                            invite_checks_done += 1
                            invite_info = await _with_rpc_timeout(client(CheckChatInviteRequest(cand.value)))
                            if getattr(invite_info, "request_needed", False):
                                await self._mark_seen_candidate(user_id, cand.kind, cand.value, "rejected_request_needed", "requires admin approval")
                                await self._append_log(
                                    rule_id,
                                    user_id,
                                    "skipped_request_needed",
                                    detail="Private invite requires admin approval",
                                    bot_ref=str(bot_ref),
                                    candidate=cand.raw_url,
                                    candidate_kind=cand.kind,
                                )
                                continue

                            if joins_done_this_run > 0:
                                await self._jitter_sleep(*JOIN_DELAY_RANGE)
                            private_trials_used += 1
                            import_res = await _with_rpc_timeout(client(ImportChatInviteRequest(cand.value)))
                            joins_done_this_run += 1
                            await self._record_action(user_id, "join", rule_id)
                            chat_entity = await self._extract_chat_from_import_result(import_res)
                            chat_title = (
                                getattr(chat_entity, "title", None)
                                or getattr(invite_info, "title", None)
                                or cand.raw_url
                            )
                            msgs = [m async for m in client.iter_messages(chat_entity, limit=inspect_limit)]
                            match_count, cand_res, sample = _inspect_messages_for_show(
                                msgs,
                                rule_title,
                                aliases,
                                last_season=rule_last_season,
                                last_episode=rule_last_episode,
                                ended_seasons=rule_ended_seasons,
                                rule_language=rule_language,
                                chat_title=str(chat_title or ""),
                                chat_username=str(getattr(chat_entity, "username", "") or ""),
                                chat_about=str(getattr(chat_entity, "about", "") or ""),
                                match_profile=match_profile,
                            )
                            if match_count == 0:
                                await self._mark_seen_candidate(user_id, cand.kind, cand.value, "rejected_no_match", f"0 matches in {len(msgs)} msgs")
                                leaves_day = await self._count_recent_actions(user_id, "leave", 86400.0)
                                if leaves_day < max_leaves_per_day:
                                    await self._jitter_sleep(*BEFORE_LEAVE_DELAY_RANGE)
                                    try:
                                        await _with_rpc_timeout(client(LeaveChannelRequest(chat_entity)))
                                        await self._record_action(user_id, "leave", rule_id)
                                    except Exception as leave_exc:
                                        if await _handle_safety_error(leave_exc, bot_ref=str(bot_ref), cand_url=cand.raw_url):
                                            break
                                        logger.warning("Failed to leave non-matching chat %s: %s", chat_title, leave_exc)
                                    await self._append_log(
                                        rule_id,
                                        user_id,
                                        "left_no_match",
                                        detail=f"Inspected {len(msgs)} msgs in '{chat_title}', no match",
                                        bot_ref=str(bot_ref),
                                        candidate=cand.raw_url,
                                        candidate_kind=cand.kind,
                                    )
                                else:
                                    await self._append_log(
                                        rule_id,
                                        user_id,
                                        "leave_budget_reached",
                                        detail=f"Kept '{chat_title}' (no match, leaves_day={leaves_day}/{max_leaves_per_day})",
                                        bot_ref=str(bot_ref),
                                        candidate=cand.raw_url,
                                        candidate_kind=cand.kind,
                                    )
                                continue

                            await self._mark_seen_candidate(user_id, cand.kind, cand.value, "joined", f"{match_count} matches")
                            joined_chats.append(
                                {
                                    "id": str(getattr(chat_entity, "id", "")),
                                    "title": str(chat_title),
                                    "candidate": cand.raw_url,
                                    "kind": cand.kind,
                                    "match_count": match_count,
                                    "best_resolution": cand_res,
                                    "sample": sample,
                                }
                            )
                            if cand_res > best_resolution:
                                best_resolution = cand_res
                            if cand_res >= target_quality:
                                met_target = True
                            await self._append_log(
                                rule_id,
                                user_id,
                                "joined_match",
                                detail=f"Kept '{chat_title}' ({match_count} match(es), best={cand_res}p)",
                                bot_ref=str(bot_ref),
                                candidate=cand.raw_url,
                                candidate_kind=cand.kind,
                                resolution=cand_res,
                                match_count=match_count,
                            )

                        elif cand.kind == "chat_name":
                            search_res = await _with_rpc_timeout(
                                client(ContactsSearchRequest(q=cand.value, limit=5))
                            )
                            found_chats = list(getattr(search_res, "chats", None) or [])
                            matched_any_channel = False
                            for chat_entity in found_chats:
                                if circuit_tripped or met_target or len(joined_chats) >= max_joined:
                                    break
                                if not _is_channel_or_supergroup(chat_entity, bot_id_str=bot_id_str):
                                    continue
                                chat_title = (
                                    getattr(chat_entity, "title", None)
                                    or getattr(chat_entity, "username", None)
                                    or ""
                                )
                                if not _chat_title_matches_candidate(str(chat_title), cand.value):
                                    continue
                                matched_any_channel = True
                                ch_ref = getattr(chat_entity, "username", None) or str(chat_title)
                                msgs = [m async for m in client.iter_messages(chat_entity, limit=inspect_limit)]
                                match_count, cand_res, sample = _inspect_messages_for_show(
                                    msgs,
                                    rule_title,
                                    aliases,
                                    last_season=rule_last_season,
                                    last_episode=rule_last_episode,
                                    ended_seasons=rule_ended_seasons,
                                    rule_language=rule_language,
                                    chat_title=str(chat_title or ""),
                                    chat_username=str(getattr(chat_entity, "username", "") or ""),
                                    chat_about=str(getattr(chat_entity, "about", "") or ""),
                                )
                                if match_count == 0:
                                    await self._append_log(
                                        rule_id,
                                        user_id,
                                        "skipped_no_match",
                                        detail=f"Global search '{cand.value}' -> '{chat_title}' had 0 matches in {len(msgs)} msgs",
                                        bot_ref=str(bot_ref),
                                        candidate=str(ch_ref),
                                        candidate_kind=cand.kind,
                                    )
                                    continue
                                if joins_done_this_run > 0:
                                    await self._jitter_sleep(*JOIN_DELAY_RANGE)
                                await _with_rpc_timeout(client(JoinChannelRequest(chat_entity)))
                                joins_done_this_run += 1
                                await self._record_action(user_id, "join", rule_id)
                                await self._mark_seen_candidate(
                                    user_id,
                                    cand.kind,
                                    cand.value,
                                    "joined",
                                    f"{match_count} matches via {chat_title}",
                                )
                                joined_chats.append(
                                    {
                                        "id": str(getattr(chat_entity, "id", "")),
                                        "title": str(chat_title),
                                        "candidate": str(ch_ref),
                                        "kind": cand.kind,
                                        "match_count": match_count,
                                        "best_resolution": cand_res,
                                        "sample": sample,
                                    }
                                )
                                if cand_res > best_resolution:
                                    best_resolution = cand_res
                                if cand_res >= target_quality:
                                    met_target = True
                                await self._append_log(
                                    rule_id,
                                    user_id,
                                    "joined_match",
                                    detail=f"Joined '{chat_title}' via chat-name search '{cand.value}' ({match_count} match(es), best={cand_res}p)",
                                    bot_ref=str(bot_ref),
                                    candidate=str(ch_ref),
                                    candidate_kind=cand.kind,
                                    resolution=cand_res,
                                    match_count=match_count,
                                )
                                logger.info(
                                    "Joined matching chat via name search rule=%s query='%s' title='%s' matches=%d best=%sp",
                                    rule_id,
                                    cand.value,
                                    chat_title,
                                    match_count,
                                    cand_res,
                                )
                                break
                            if not matched_any_channel:
                                await self._mark_seen_candidate(
                                    user_id,
                                    cand.kind,
                                    cand.value,
                                    "rejected_no_match",
                                    "no matching channel in global search",
                                )
                                await self._append_log(
                                    rule_id,
                                    user_id,
                                    "skipped_not_channel",
                                    detail=f"Global search for '{cand.value}' returned no matching channel/supergroup",
                                    bot_ref=str(bot_ref),
                                    candidate=cand.raw_url,
                                    candidate_kind=cand.kind,
                                )

                        else:
                            chat_entity = await _with_rpc_timeout(client.get_entity(cand.value))
                            if not _is_channel_or_supergroup(chat_entity, bot_id_str=bot_id_str):
                                await self._mark_seen_candidate(
                                    user_id,
                                    cand.kind,
                                    cand.value,
                                    "rejected_not_channel",
                                    "entity is not a channel or supergroup",
                                )
                                await self._append_log(
                                    rule_id,
                                    user_id,
                                    "skipped_not_channel",
                                    detail=f"Skipped non-channel/bot entity '{cand.value}'",
                                    bot_ref=str(bot_ref),
                                    candidate=cand.raw_url,
                                    candidate_kind=cand.kind,
                                )
                                logger.info(
                                    "Skipped non-channel candidate rule=%s bot=%s cand=%s",
                                    rule_id,
                                    bot_ref_str,
                                    cand.raw_url,
                                )
                                continue
                            chat_title = (
                                getattr(chat_entity, "title", None)
                                or getattr(chat_entity, "username", None)
                                or cand.value
                            )
                            msgs = [m async for m in client.iter_messages(chat_entity, limit=inspect_limit)]
                            match_count, cand_res, sample = _inspect_messages_for_show(
                                msgs,
                                rule_title,
                                aliases,
                                last_season=rule_last_season,
                                last_episode=rule_last_episode,
                                ended_seasons=rule_ended_seasons,
                                rule_language=rule_language,
                                chat_title=str(chat_title or ""),
                                chat_username=str(getattr(chat_entity, "username", "") or ""),
                                chat_about=str(getattr(chat_entity, "about", "") or ""),
                                match_profile=match_profile,
                            )
                            if match_count == 0:
                                await self._mark_seen_candidate(user_id, cand.kind, cand.value, "rejected_no_match", f"0 matches in {len(msgs)} msgs")
                                await self._append_log(
                                    rule_id,
                                    user_id,
                                    "skipped_no_match",
                                    detail=f"Inspected {len(msgs)} msgs in '{chat_title}' before join, no match",
                                    bot_ref=str(bot_ref),
                                    candidate=cand.raw_url,
                                    candidate_kind=cand.kind,
                                )
                                continue

                            if joins_done_this_run > 0:
                                await self._jitter_sleep(*JOIN_DELAY_RANGE)
                            await _with_rpc_timeout(client(JoinChannelRequest(chat_entity)))
                            joins_done_this_run += 1
                            await self._record_action(user_id, "join", rule_id)
                            await self._mark_seen_candidate(user_id, cand.kind, cand.value, "joined", f"{match_count} matches")
                            joined_chats.append(
                                {
                                    "id": str(getattr(chat_entity, "id", "")),
                                    "title": str(chat_title),
                                    "candidate": cand.raw_url,
                                    "kind": cand.kind,
                                    "match_count": match_count,
                                    "best_resolution": cand_res,
                                    "sample": sample,
                                }
                            )
                            if cand_res > best_resolution:
                                best_resolution = cand_res
                            if cand_res >= target_quality:
                                met_target = True
                            await self._append_log(
                                rule_id,
                                user_id,
                                "joined_match",
                                detail=f"Joined '{chat_title}' ({match_count} match(es), best={cand_res}p)",
                                bot_ref=str(bot_ref),
                                candidate=cand.raw_url,
                                candidate_kind=cand.kind,
                                resolution=cand_res,
                                match_count=match_count,
                            )
                            logger.info(
                                "Joined matching chat rule=%s title='%s' matches=%d best=%sp",
                                rule_id,
                                chat_title,
                                match_count,
                                cand_res,
                            )
                    except Exception as exc:
                        if await _handle_safety_error(exc, bot_ref=str(bot_ref), cand_url=cand.raw_url):
                            break
                        if _is_dead_candidate_error(exc):
                            await self._mark_seen_candidate(
                                user_id,
                                cand.kind,
                                cand.value,
                                "rejected_dead",
                                str(exc)[:200],
                            )
                            await self._append_log(
                                rule_id,
                                user_id,
                                "skipped_dead_candidate",
                                detail=str(exc),
                                bot_ref=str(bot_ref),
                                candidate=cand.raw_url,
                                candidate_kind=cand.kind,
                            )
                            logger.info(
                                "Skipped dead candidate rule=%s cand=%s err=%s",
                                rule_id,
                                cand.raw_url,
                                exc,
                            )
                            continue
                        last_error = str(exc)
                        await self._append_log(
                            rule_id,
                            user_id,
                            "candidate_error",
                            detail=str(exc),
                            bot_ref=str(bot_ref),
                            candidate=cand.raw_url,
                            candidate_kind=cand.kind,
                        )

            stop_reason = (
                "circuit_breaker_paused"
                if circuit_tripped
                else (
                    "target_quality_met"
                    if met_target
                    else ("max_joined_reached" if len(joined_chats) >= max_joined else "candidates_exhausted")
                )
            )
            final_status = "paused" if circuit_tripped else "completed"
            merged_joined = _merge_joined_chats(existing_joined_chats, joined_chats)
            merged_best_res = max(existing_best_resolution, best_resolution)
            state_last_error = last_error
            if final_status == "completed" and (
                len(merged_joined) >= 1
                or (state_last_error and _DEAD_CANDIDATE_RE.search(state_last_error))
            ):
                state_last_error = None
            await self._upsert_state(
                rule_id=rule_id,
                user_id=user_id,
                status=final_status,
                last_discovered_at=time.time(),
                last_reason=f"{reason}:{stop_reason}",
                joined_count=len(merged_joined),
                best_resolution=merged_best_res,
                target_quality=target_quality,
                met_target_quality=met_target or (merged_best_res >= target_quality),
                joined_chats=merged_joined,
                last_error=state_last_error,
            )
            await self._append_log(
                rule_id,
                user_id,
                final_status,
                detail=f"stop={stop_reason}, joined={len(merged_joined)}, new_joined={len(joined_chats)}, direct_hits={direct_hits_total}, best={merged_best_res}p",
                resolution=merged_best_res,
                match_count=sum(c.get("match_count", 0) for c in joined_chats) + direct_hits_total,
            )
            logger.info(
                "Discovery %s rule=%s stop=%s joined=%d new=%d direct_hits=%d best=%sp",
                final_status,
                rule_id,
                stop_reason,
                len(merged_joined),
                len(joined_chats),
                direct_hits_total,
                merged_best_res,
            )
            if joined_chats:
                try:
                    from app.services.series_tracker import series_tracker as _st

                    existing_sources = list(rule.get("source_channels") or [])
                    if existing_sources:
                        new_ids = [str(ch.get("id")).strip() for ch in joined_chats if ch.get("id")]
                        merged_sources = list(dict.fromkeys([*existing_sources, *new_ids]))
                        if merged_sources != existing_sources:
                            await _st.update_rule(
                                rule_id=rule_id,
                                user_id=user_id,
                                patch={"source_channels": merged_sources},
                            )
                    if hasattr(_st, "scan_now") and callable(_st.scan_now):
                        await _st.scan_now(user_id=user_id, rule_id=rule_id, client=client)
                except Exception as scan_exc:
                    logger.debug(
                        "Post-discovery scan_now skipped for rule=%s: %s",
                        rule_id,
                        scan_exc,
                    )
        except Exception as exc:
            last_error = str(exc)
            merged_joined = _merge_joined_chats(existing_joined_chats, joined_chats)
            merged_best_res = max(existing_best_resolution, best_resolution)
            await self._upsert_state(
                rule_id=rule_id,
                user_id=user_id,
                status="error",
                last_discovered_at=time.time(),
                last_reason=reason,
                joined_count=len(merged_joined),
                best_resolution=merged_best_res,
                target_quality=target_quality,
                met_target_quality=met_target or (merged_best_res >= target_quality),
                joined_chats=merged_joined,
                last_error=last_error,
            )
            await self._append_log(rule_id, user_id, "error", detail=last_error)
            logger.info("Discovery error rule=%s err=%s", rule_id, last_error)
        finally:
            self._running_rules.discard(key)

        return await self.get_rule_status(rule_id=rule_id, user_id=user_id)

    def schedule_discovery(
        self,
        rule: Dict[str, Any],
        client: Any,
        user_id: str = "default",
        reason: str = "auto_new_show",
    ) -> Optional[asyncio.Task]:
        """Fire-and-forget background discovery task for a rule."""
        if client is None:
            return None
        rule_id = str(rule["id"])
        key = (user_id, rule_id)
        existing = self._background_tasks.get(key)
        if existing and not existing.done():
            return existing

        async def _runner() -> None:
            try:
                await self.discover_for_rule(rule=rule, client=client, user_id=user_id, reason=reason)
            finally:
                self._background_tasks.pop(key, None)

        task = asyncio.create_task(_runner())
        self._background_tasks[key] = task
        return task


    async def get_undiscovered_rules(
        self,
        rules: Sequence[Dict[str, Any]],
        user_id: str = "default",
    ) -> List[Dict[str, Any]]:
        """Return enabled rules that have never completed a discovery run."""
        undiscovered: List[Dict[str, Any]] = []
        for rule in rules:
            if not rule.get("enabled", True):
                continue
            state = await self.get_rule_status(rule_id=str(rule["id"]), user_id=user_id, include_logs=False)
            if float(state.get("last_discovered_at") or 0.0) <= 0.0:
                undiscovered.append(rule)
        return undiscovered

    async def run_one_time_discovery(
        self,
        rules: Sequence[Dict[str, Any]],
        client: Any,
        user_id: str = "default",
    ) -> List[Dict[str, Any]]:
        """Run discovery once for every enabled tracked show that has not been discovered yet."""
        targets = await self.get_undiscovered_rules(rules, user_id=user_id)
        results: List[Dict[str, Any]] = []
        for rule in targets:
            res = await self.discover_for_rule(
                rule=rule,
                client=client,
                user_id=user_id,
                reason="one_time_backfill",
            )
            results.append(res)
        return results

    async def get_latest_posted_at_for_rule(self, rule_id: str, user_id: str = "default") -> float:
        """Return the latest file `posted_at` (or `detected_at`) timestamp for a rule."""
        async with aiosqlite.connect(str(self.db_path), timeout=10.0) as db:
            cur = await db.execute(
                """
                SELECT MAX(COALESCE(NULLIF(posted_at, 0), detected_at))
                FROM tracked_episode_releases
                WHERE rule_id = ? AND user_id = ?;
                """,
                (rule_id, user_id),
            )
            row = await cur.fetchone()
        return float(row[0] or 0.0) if row and row[0] else 0.0

    async def check_and_rediscover_stale(
        self,
        rules: Sequence[Dict[str, Any]],
        client: Any,
        user_id: str = "default",
        now: Optional[float] = None,
    ) -> List[Dict[str, Any]]:
        """Re-run discovery for enabled rules with no new files after `stale_days` (default 5, range 5-7)."""
        config = await self.get_config(user_id=user_id)
        if not config.get("bot_ids") and not config.get("bots_configured") and client is not None:
            config = await self.auto_configure_search_bots(client=client, user_id=user_id)
        if not config.get("bot_ids"):
            return []
        stale_secs = _clamp_stale_days(config.get("stale_days", DEFAULT_STALE_DAYS)) * 86400.0
        current_ts = float(now if now is not None else time.time())
        results: List[Dict[str, Any]] = []

        for rule in rules:
            if not rule.get("enabled", True):
                continue
            rule_id = str(rule["id"])
            state = await self.get_rule_status(rule_id=rule_id, user_id=user_id, include_logs=False)
            last_disc = float(state.get("last_discovered_at") or 0.0)
            if last_disc > 0 and (current_ts - last_disc) < stale_secs:
                continue

            last_posted = await self.get_latest_posted_at_for_rule(rule_id=rule_id, user_id=user_id)
            reference_ts = max(last_posted, float(rule.get("created_at") or 0.0))
            if reference_ts > 0 and (current_ts - reference_ts) < stale_secs:
                continue

            res = await self.discover_for_rule(
                rule=rule,
                client=client,
                user_id=user_id,
                reason="periodic_stale_rediscovery",
            )
            results.append(res)
        return results


show_bot_discovery = ShowBotDiscoveryService()
