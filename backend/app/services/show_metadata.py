"""
Fast, cached web metadata lookup for tracked web series via TVmaze public API.
No API key required. All failures degrade gracefully to `None`.
"""

from __future__ import annotations

import datetime
import html
import logging
import re
import time
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import quote

import httpx

logger = logging.getLogger("show_metadata")

_TVMAZE_SINGLESEARCH_URL = "https://api.tvmaze.com/singlesearch/shows"
_CACHE_TTL_FOUND_SECS = 6 * 3600.0
_CACHE_TTL_MISS_SECS = 600.0
_CACHE_MAX_ENTRIES = 256
_REQUEST_TIMEOUT_SECS = 6.0

_HTML_TAG_RE = re.compile(r"<[^>]+>")
_WS_RE = re.compile(r"\s+")

_cache: Dict[str, Tuple[float, Optional[Dict[str, Any]]]] = {}


def _strip_html(text: Optional[str]) -> Optional[str]:
    if not text:
        return None
    cleaned = _HTML_TAG_RE.sub(" ", str(text))
    cleaned = html.unescape(cleaned)
    cleaned = _WS_RE.sub(" ", cleaned).strip()
    return cleaned or None


def _normalize_query(query: str) -> str:
    return _WS_RE.sub(" ", (query or "").strip()).lower()


def _prune_cache(now: float) -> None:
    if len(_cache) < _CACHE_MAX_ENTRIES:
        return
    expired = [k for k, (exp, _) in _cache.items() if exp <= now]
    for k in expired:
        _cache.pop(k, None)
    if len(_cache) >= _CACHE_MAX_ENTRIES:
        oldest_key = min(_cache.keys(), key=lambda k: _cache[k][0])
        _cache.pop(oldest_key, None)


def _extract_episode_stats(episodes: List[Dict[str, Any]]) -> Tuple[Optional[int], Optional[int], Optional[int]]:
    """Return `(total_seasons, latest_aired_season, latest_aired_episode)` from TVmaze embedded episodes."""
    if not episodes:
        return None, None, None

    today_str = datetime.date.today().isoformat()
    seasons: set[int] = set()
    latest_aired: Optional[Tuple[str, int, int]] = None

    for ep in episodes:
        if not isinstance(ep, dict):
            continue
        season_num = ep.get("season")
        ep_num = ep.get("number")
        if isinstance(season_num, int) and season_num > 0:
            seasons.add(season_num)
        airdate = str(ep.get("airdate") or "").strip()
        if (
            isinstance(season_num, int)
            and season_num > 0
            and isinstance(ep_num, int)
            and ep_num > 0
            and airdate
            and airdate <= today_str
        ):
            cand = (airdate, season_num, ep_num)
            if latest_aired is None or cand > latest_aired:
                latest_aired = cand

    total_seasons = max(seasons) if seasons else None
    if latest_aired is None:
        # Fall back to highest numbered regular episode if no past airdate was populated
        best_ep: Optional[Tuple[int, int]] = None
        for ep in episodes:
            s_num = ep.get("season")
            e_num = ep.get("number")
            if isinstance(s_num, int) and s_num > 0 and isinstance(e_num, int) and e_num > 0:
                if best_ep is None or (s_num, e_num) > best_ep:
                    best_ep = (s_num, e_num)
        if best_ep is not None:
            return total_seasons, best_ep[0], best_ep[1]
        return total_seasons, None, None

    return total_seasons, latest_aired[1], latest_aired[2]


def _parse_tvmaze_show(payload: Dict[str, Any]) -> Dict[str, Any]:
    image = payload.get("image") or {}
    poster_url = image.get("original") or image.get("medium") or None
    network_obj = payload.get("network") or payload.get("webChannel") or {}
    network_name = network_obj.get("name") or "" if isinstance(network_obj, dict) else ""
    externals = payload.get("externals") or {}
    imdb_id = externals.get("imdb") or None if isinstance(externals, dict) else None
    genres = [str(g).strip() for g in (payload.get("genres") or []) if str(g).strip()]
    embedded = payload.get("_embedded") or {}
    episodes = embedded.get("episodes") if isinstance(embedded, dict) else None
    total_seasons, latest_season, latest_episode = _extract_episode_stats(episodes or [])

    premiered_str = str(payload.get("premiered") or "").strip() or None
    year_str = premiered_str[:4] if (premiered_str and len(premiered_str) >= 4 and premiered_str[:4].isdigit()) else None

    return {
        "title": str(payload.get("name") or "").strip(),
        "poster_url": str(poster_url).strip() if poster_url else None,
        "overview": _strip_html(payload.get("summary")),
        "web_status": str(payload.get("status") or "").strip() or None,
        "web_seasons": total_seasons,
        "web_latest_season": latest_season,
        "web_latest_episode": latest_episode,
        "language": str(payload.get("language") or "").strip() or None,
        "genres": genres,
        "network": str(network_name).strip() or None,
        "premiered": premiered_str,
        "year": year_str,
        "web_url": str(payload.get("url") or "").strip() or None,
        "imdb_id": str(imdb_id).strip() if imdb_id else None,
        "tvmaze_id": payload.get("id"),
        "aliases": [],
        "source": "tvmaze",
    }


_EXPLICIT_YEAR_RE = re.compile(r"(?<!\d)(199\d|20[0-2]\d|203[0-5])(?!\d)")


def build_show_search_queries(
    rule_or_meta: Dict[str, Any],
    max_queries: int = 4,
) -> List[str]:
    """
    Deterministically build deduplicated Telegram/bot search queries from locked web metadata.
    Order: official title, title + language, title + active/latest season, top aliases.
    """
    title = _WS_RE.sub(" ", str(rule_or_meta.get("title") or "").strip())
    if not title:
        return []

    language = _WS_RE.sub(" ", str(rule_or_meta.get("language") or "").strip())
    aliases = [
        _WS_RE.sub(" ", str(a).strip())
        for a in (rule_or_meta.get("aliases") or [])
        if str(a).strip()
    ]
    last_s = int(rule_or_meta.get("last_season") or 0)
    latest_s = int(rule_or_meta.get("web_latest_season") or rule_or_meta.get("web_seasons") or 0)
    target_s = last_s if last_s > 0 else latest_s

    raw_candidates: List[str] = [title]
    if language and language.lower() not in title.lower():
        raw_candidates.append(f"{title} {language}")
    if target_s > 0:
        season_tag = f"S{target_s:02d}"
        if season_tag.lower() not in title.lower():
            raw_candidates.append(f"{title} {season_tag}")
    for alias in aliases[:2]:
        raw_candidates.append(alias)

    queries: List[str] = []
    seen: set[str] = set()
    for q in raw_candidates:
        norm = q.lower()
        if not norm or norm in seen:
            continue
        seen.add(norm)
        queries.append(q)
        if len(queries) >= max(1, int(max_queries)):
            break
    return queries


def build_file_match_profile(rule_or_meta: Dict[str, Any]) -> Dict[str, Any]:
    """
    Build a shared matching contract used by both ShowBotDiscoveryService and SeriesTrackerService.
    """
    title = str(rule_or_meta.get("title") or "").strip()
    aliases = [str(a).strip() for a in (rule_or_meta.get("aliases") or []) if str(a).strip()]
    language = str(rule_or_meta.get("language") or "").strip() or None
    premiered = str(rule_or_meta.get("premiered") or "").strip() or None
    raw_year = rule_or_meta.get("year")
    year: Optional[int] = None
    if raw_year is not None and str(raw_year).isdigit() and len(str(raw_year)) == 4:
        year = int(raw_year)
    elif premiered and len(premiered) >= 4 and premiered[:4].isdigit():
        year = int(premiered[:4])

    web_seasons = rule_or_meta.get("web_seasons")
    max_season = int(web_seasons) if (web_seasons is not None and int(web_seasons) > 0) else None
    latest_s = rule_or_meta.get("web_latest_season")
    latest_season = int(latest_s) if (latest_s is not None and int(latest_s) > 0) else None
    ended_seasons = sorted({int(s) for s in (rule_or_meta.get("ended_seasons") or []) if int(s) > 0})

    title_tokens = [tok for tok in re.findall(r"[a-z0-9]+", title.lower()) if tok]
    alias_token_sets = [
        [tok for tok in re.findall(r"[a-z0-9]+", a.lower()) if tok]
        for a in aliases
    ]
    web_status = str(rule_or_meta.get("web_status") or "").strip() or None

    return {
        "title": title,
        "title_tokens": title_tokens,
        "aliases": aliases,
        "alias_token_sets": alias_token_sets,
        "language": language,
        "premiered": premiered,
        "year": year,
        "web_status": web_status,
        "max_season": max_season,
        "latest_season": latest_season,
        "ended_seasons": ended_seasons,
    }


def has_year_mismatch(filename: str, profile: Dict[str, Any]) -> Optional[int]:
    """
    Return a mismatched 4-digit year found in `filename` if it clearly conflicts with
    the show's locked premiered year, or `None` if compatible / unknown.
    """
    show_year = profile.get("year")
    if not isinstance(show_year, int) or not (1990 <= show_year <= 2035):
        return None
    if not filename:
        return None

    allowed_blob = " ".join(
        [str(profile.get("title") or ""), *(str(a) for a in (profile.get("aliases") or []))]
    ).lower()

    years_found = [int(m.group(1)) for m in _EXPLICIT_YEAR_RE.finditer(filename)]
    if not years_found:
        return None

    is_multi_or_running = (
        (isinstance(profile.get("max_season"), int) and profile["max_season"] >= 2)
        or str(profile.get("web_status") or "").lower() == "running"
    )
    current_year = datetime.date.today().year

    for fy in years_found:
        if str(fy) in allowed_blob:
            continue
        if fy < show_year - 1:
            return fy
        if is_multi_or_running:
            if fy > current_year + 1:
                return fy
        else:
            if abs(fy - show_year) >= 2:
                return fy
    return None


async def lookup_show_metadata(query: str) -> Optional[Dict[str, Any]]:
    """
    Look up show metadata from the public TVmaze API with in-memory TTL caching.
    Returns `None` when no show matches or on any network/parsing failure.
    """
    norm_q = _normalize_query(query)
    if len(norm_q) < 2:
        return None

    now = time.monotonic()
    cached = _cache.get(norm_q)
    if cached is not None:
        exp, value = cached
        if exp > now:
            return dict(value) if value is not None else None
        _cache.pop(norm_q, None)

    url = f"{_TVMAZE_SINGLESEARCH_URL}?q={quote(query.strip())}&embed=episodes"
    result: Optional[Dict[str, Any]] = None
    try:
        async with httpx.AsyncClient(timeout=_REQUEST_TIMEOUT_SECS, follow_redirects=True) as client:
            resp = await client.get(url, headers={"Accept": "application/json"})
        if resp.status_code == 200:
            data = resp.json()
            if isinstance(data, dict) and data.get("name"):
                result = _parse_tvmaze_show(data)
        elif resp.status_code == 404:
            result = None
        else:
            logger.debug("TVmaze lookup HTTP %s for query=%r", resp.status_code, query)
            return None
    except Exception as exc:
        logger.debug("TVmaze lookup failed for query=%r: %s", query, exc)
        return None

    ttl = _CACHE_TTL_FOUND_SECS if result is not None else _CACHE_TTL_MISS_SECS
    _prune_cache(now)
    _cache[norm_q] = (now + ttl, dict(result) if result is not None else None)
    return dict(result) if result is not None else None


def clear_metadata_cache() -> None:
    """Clear the in-memory metadata cache (useful for tests)."""
    _cache.clear()
