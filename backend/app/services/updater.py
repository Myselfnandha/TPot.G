"""GitHub release auto-update check and platform-aware installer service."""

from __future__ import annotations

import hashlib
import logging
import os
import platform
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple, Union

import httpx

from app import config

logger = logging.getLogger("updater")

CACHE_TTL_SECONDS = 300.0
DOCKER_PULL_COMMAND = "docker pull ghcr.io/myselfnandha/tpot.g:latest && docker compose up -d"

_update_cache: Dict[str, Any] = {
    "timestamp": 0.0,
    "data": None,
    "key": None,
}

_ARCH_ALIASES: Dict[str, Tuple[str, ...]] = {
    "amd64": ("amd64", "x86_64", "x64"),
    "arm64": ("arm64", "aarch64"),
}


def _prefs_path() -> Path:
    return Path(config.DATA_DIR) / "update_preferences.json"


def get_update_preferences() -> Dict[str, bool]:
    """Reads persisted update channel preferences (default: major-only stable)."""
    p = _prefs_path()
    if p.exists():
        try:
            import json
            raw = json.loads(p.read_text(encoding="utf-8"))
            return {
                "include_minor": bool(raw.get("include_minor", False)),
                "include_beta": bool(raw.get("include_beta", False)),
            }
        except Exception:
            pass
    return {"include_minor": False, "include_beta": False}


def set_update_preferences(
    include_minor: Optional[bool] = None,
    include_beta: Optional[bool] = None,
) -> Dict[str, bool]:
    """Persists update channel preferences and clears cached release results."""
    import json
    prefs = get_update_preferences()
    if include_minor is not None:
        prefs["include_minor"] = bool(include_minor)
    if include_beta is not None:
        prefs["include_beta"] = bool(include_beta)
    p = _prefs_path()
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(json.dumps(prefs, indent=2), encoding="utf-8")
    clear_update_cache()
    return prefs


def clear_update_cache() -> None:
    """Clears the in-memory update check cache."""
    _update_cache["timestamp"] = 0.0
    _update_cache["data"] = None
    _update_cache["key"] = None


def parse_semver(tag: str) -> Tuple[Tuple[int, ...], int, Tuple[Tuple[int, Union[int, str]], ...]]:
    """Parses a semver tag (e.g. 'v1.2.3' or '1.2.3-beta.1') into a comparable tuple."""
    cleaned = str(tag or "").strip().lstrip("vV")
    cleaned = cleaned.split("+", 1)[0]
    if "-" in cleaned:
        core_str, pre_str = cleaned.split("-", 1)
    else:
        core_str, pre_str = cleaned, ""

    core_parts: List[int] = []
    for part in core_str.split("."):
        digits = "".join(ch for ch in part if ch.isdigit())
        core_parts.append(int(digits) if digits else 0)
    while len(core_parts) < 3:
        core_parts.append(0)

    if not pre_str:
        return (tuple(core_parts), 1, ())

    pre_parts: List[Tuple[int, Union[int, str]]] = []
    for token in pre_str.split("."):
        if token.isdigit():
            pre_parts.append((0, int(token)))
        else:
            pre_parts.append((1, token.lower()))
    return (tuple(core_parts), 0, tuple(pre_parts))


def is_newer_version(latest: str, current: str) -> bool:
    """Returns True if `latest` semver is strictly newer than `current`."""
    if not latest:
        return False
    return parse_semver(latest) > parse_semver(current)


def is_release_eligible(
    latest: str,
    current: str,
    is_prerelease: bool = False,
    include_minor: bool = False,
    include_beta: bool = False,
) -> bool:
    """Applies channel policy: major-only stable by default, optional minor and beta."""
    if not latest:
        return False
    l_core, l_stable_flag, _ = parse_semver(latest)
    c_core, _, _ = parse_semver(current)
    effective_prerelease = bool(is_prerelease or l_stable_flag == 0)
    if effective_prerelease and not include_beta:
        return False
    if not is_newer_version(latest, current):
        return False
    if not effective_prerelease and not include_minor:
        if (l_core[0] if l_core else 0) <= (c_core[0] if c_core else 0):
            return False
    return True


def is_docker() -> bool:
    """Returns True when running inside a Docker container."""
    return Path("/.dockerenv").exists()


def _is_debian_like_linux() -> bool:
    """Returns True only on Debian/Ubuntu derivatives where .deb packages apply."""
    os_release = Path("/etc/os-release")
    if os_release.exists():
        try:
            text = os_release.read_text(encoding="utf-8", errors="ignore").lower()
            for line in text.splitlines():
                if line.startswith(("id=", "id_like=")):
                    val = line.split("=", 1)[1].strip().strip('"').strip("'")
                    tokens = set(val.replace(",", " ").split())
                    if tokens & {"debian", "ubuntu", "linuxmint", "pop", "raspbian"}:
                        return True
                    if line.startswith("id=") and val in {"arch", "manjaro", "endeavouros", "fedora", "rhel", "centos", "alpine", "opensuse", "nixos"}:
                        return False
        except OSError:
            pass
    return Path("/etc/debian_version").exists()


def detect_install_method(
    platform_name: Optional[str] = None,
    is_appimage: Optional[bool] = None,
    has_dpkg: Optional[bool] = None,
    in_docker: Optional[bool] = None,
) -> str:
    """Detects how the application is installed ('docker', 'appimage', 'deb', 'windows_installer', 'macos_dmg', or 'unknown')."""
    docker_env = is_docker() if in_docker is None else in_docker
    if docker_env:
        return "docker"

    plat = platform_name or detect_platform()
    if plat == "linux":
        running_appimage = bool(os.getenv("APPIMAGE")) if is_appimage is None else is_appimage
        if running_appimage:
            return "appimage"
        if has_dpkg is True:
            return "deb"
        if has_dpkg is None and _is_debian_like_linux() and shutil.which("dpkg") is not None:
            return "deb"
        return "unknown"
    if plat == "windows":
        return "windows_installer"
    if plat == "darwin":
        return "macos_dmg"
    return "unknown"


def detect_platform() -> str:
    """Detects normalized runtime OS ('linux', 'windows', 'darwin')."""
    if sys.platform.startswith("linux"):
        return "linux"
    if sys.platform == "win32":
        return "windows"
    if sys.platform == "darwin":
        return "darwin"
    return platform.system().lower()


def detect_arch() -> str:
    """Detects normalized CPU architecture ('amd64', 'arm64', or raw machine)."""
    machine = platform.machine().lower()
    if machine in ("x86_64", "amd64"):
        return "amd64"
    if machine in ("aarch64", "arm64"):
        return "arm64"
    return machine


def _matches_arch(filename: str, arch: str) -> bool:
    lower_name = filename.lower()
    aliases = _ARCH_ALIASES.get(arch, (arch,))
    return any(alias in lower_name for alias in aliases)


def _find_matching_asset(
    assets: List[Dict[str, Any]],
    suffixes: Tuple[str, ...],
    arch: str,
) -> Optional[Dict[str, Any]]:
    for suffix in suffixes:
        candidates = [
            a for a in assets
            if str(a.get("name", "")).lower().endswith(suffix.lower())
        ]
        if not candidates:
            continue
        arch_matched = [a for a in candidates if _matches_arch(str(a.get("name", "")), arch)]
        chosen = arch_matched[0] if arch_matched else candidates[0]
        return {
            "name": chosen.get("name", ""),
            "url": chosen.get("browser_download_url", ""),
            "size": chosen.get("size", 0),
        }
    return None


def select_asset(
    assets: List[Dict[str, Any]],
    platform_name: str,
    arch: str,
    is_appimage: Optional[bool] = None,
    has_dpkg: Optional[bool] = None,
    in_docker: Optional[bool] = None,
) -> Tuple[Optional[Dict[str, Any]], Optional[str]]:
    """Selects the best matching release asset and SHA256SUMS.txt URL for the runtime."""
    sha256sums_url: Optional[str] = None
    for asset in assets:
        if str(asset.get("name", "")).lower() == "sha256sums.txt":
            sha256sums_url = asset.get("browser_download_url")
            break

    docker_env = is_docker() if in_docker is None else in_docker
    if docker_env:
        return None, sha256sums_url

    if platform_name == "linux":
        running_appimage = bool(os.getenv("APPIMAGE")) if is_appimage is None else is_appimage
        if has_dpkg is not None:
            dpkg_available = has_dpkg
        else:
            dpkg_available = _is_debian_like_linux() and (shutil.which("dpkg") is not None)
        if running_appimage:
            suffixes: Tuple[str, ...] = (".appimage", ".deb", "-portable.tar.gz", ".tar.gz")
        elif dpkg_available:
            suffixes = (".deb", "-portable.tar.gz", ".tar.gz")
        else:
            suffixes = ("-portable.tar.gz", ".tar.gz")
        return _find_matching_asset(assets, suffixes, arch), sha256sums_url

    if platform_name == "windows":
        return _find_matching_asset(assets, ("-setup.exe", ".exe", "-portable.zip", ".zip"), arch), sha256sums_url

    if platform_name == "darwin":
        return _find_matching_asset(assets, (".dmg",), arch), sha256sums_url

    return None, sha256sums_url


def parse_sha256sums(content: str, filename: str) -> Optional[str]:
    """Extracts the expected SHA256 hex digest for `filename` from SHA256SUMS.txt."""
    target = Path(filename).name
    for raw_line in content.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split(None, 1)
        if len(parts) != 2:
            continue
        digest, entry_name = parts
        entry_clean = Path(entry_name.lstrip("*").strip()).name
        if entry_clean == target:
            return digest.lower()
    return None


def compute_sha256(file_path: Path) -> str:
    """Computes the SHA256 hex digest of a file."""
    hasher = hashlib.sha256()
    with open(file_path, "rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            hasher.update(chunk)
    return hasher.hexdigest().lower()


async def check_for_update(
    force: bool = False,
    include_minor: Optional[bool] = None,
    include_beta: Optional[bool] = None,
) -> Dict[str, Any]:
    """Checks GitHub Releases for a newer version, using a 5-minute TTL cache."""
    prefs = get_update_preferences()
    eff_minor = prefs["include_minor"] if include_minor is None else bool(include_minor)
    eff_beta = prefs["include_beta"] if include_beta is None else bool(include_beta)
    cache_key = (eff_minor, eff_beta)

    now = time.monotonic()
    if (
        not force
        and _update_cache["data"] is not None
        and _update_cache.get("key") == cache_key
        and (now - _update_cache["timestamp"]) < CACHE_TTL_SECONDS
    ):
        return dict(_update_cache["data"])

    current_version = config.APP_VERSION
    platform_name = detect_platform()
    arch = detect_arch()
    docker_env = is_docker()
    api_url = (
        f"https://api.github.com/repos/{config.GITHUB_REPO}/releases?per_page=15"
        if eff_beta
        else f"https://api.github.com/repos/{config.GITHUB_REPO}/releases/latest"
    )

    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": f"TPotG-Updater/{current_version}",
    }

    async with httpx.AsyncClient(timeout=15.0, follow_redirects=True) as client:
        resp = await client.get(api_url, headers=headers)
        resp.raise_for_status()
        payload = resp.json()

    candidates: List[Dict[str, Any]] = []
    if isinstance(payload, list):
        candidates = [r for r in payload if isinstance(r, dict) and not r.get("draft")]
    elif isinstance(payload, dict) and not payload.get("draft"):
        candidates = [payload]

    chosen_release: Optional[Dict[str, Any]] = None
    best_observed: Optional[Dict[str, Any]] = None
    for rel in candidates:
        rel_tag = str(rel.get("tag_name") or "").strip()
        if not rel_tag:
            continue
        rel_ver = rel_tag.lstrip("vV")
        if best_observed is None or parse_semver(rel_ver) > parse_semver(str(best_observed.get("tag_name") or "").lstrip("vV")):
            best_observed = rel
        if is_release_eligible(
            rel_ver,
            current_version,
            is_prerelease=bool(rel.get("prerelease", False)),
            include_minor=eff_minor,
            include_beta=eff_beta,
        ):
            if chosen_release is None or parse_semver(rel_ver) > parse_semver(str(chosen_release.get("tag_name") or "").lstrip("vV")):
                chosen_release = rel

    release = chosen_release or best_observed or {}
    tag_name = str(release.get("tag_name") or "").strip()
    latest_version = tag_name.lstrip("vV")
    assets = release.get("assets") or []
    install_method = detect_install_method(platform_name, in_docker=docker_env)
    asset, sha256sums_url = select_asset(assets, platform_name, arch, in_docker=docker_env)
    asset_name_lower = str((asset or {}).get("name") or "").lower()
    if (
        not docker_env
        and asset
        and (asset_name_lower.endswith(".tar.gz") or asset_name_lower.endswith(".zip"))
    ):
        install_method = "portable"

    can_auto_install = bool(
        not docker_env
        and asset
        and install_method != "unknown"
        and (
            install_method in ("appimage", "portable", "windows_installer", "macos_dmg")
            or (install_method == "deb" and asset_name_lower.endswith(".deb"))
        )
    )

    result: Dict[str, Any] = {
        "current_version": current_version,
        "latest_version": latest_version,
        "tag_name": tag_name,
        "update_available": chosen_release is not None,
        "include_minor": eff_minor,
        "include_beta": eff_beta,
        "release_name": release.get("name") or tag_name,
        "release_notes": release.get("body") or "",
        "release_url": release.get("html_url") or "",
        "published_at": release.get("published_at") or "",
        "platform": platform_name,
        "arch": arch,
        "is_docker": docker_env,
        "install_method": install_method,
        "can_auto_install": can_auto_install,
        "asset": asset,
        "sha256sums_url": sha256sums_url,
    }

    _update_cache["timestamp"] = now
    _update_cache["data"] = result
    _update_cache["key"] = cache_key
    return dict(result)


async def _download_file(client: httpx.AsyncClient, url: str, dest: Path) -> None:
    async with client.stream("GET", url) as resp:
        resp.raise_for_status()
        with open(dest, "wb") as f:
            async for chunk in resp.aiter_bytes(chunk_size=65536):
                f.write(chunk)


def _install_deb(asset_path: Path) -> Dict[str, Any]:
    has_display = bool(os.getenv("DISPLAY") or os.getenv("WAYLAND_DISPLAY"))
    commands: List[List[str]] = []
    if has_display and shutil.which("pkexec"):
        commands.append(["pkexec", "dpkg", "-i", str(asset_path)])
    if shutil.which("sudo"):
        commands.append(["sudo", "-n", "dpkg", "-i", str(asset_path)])

    for cmd in commands:
        try:
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=120)
            if proc.returncode == 0:
                return {
                    "status": "installed",
                    "path": str(asset_path),
                    "restart_required": True,
                    "message": "Package installed successfully. Please restart the application.",
                }
        except Exception as exc:
            logger.warning("Elevation command %s failed: %s", cmd[0], exc)

    manual_cmd = f"sudo dpkg -i {asset_path}"
    return {
        "status": "downloaded_only",
        "path": str(asset_path),
        "command": manual_cmd,
        "message": f"Update downloaded and verified. Run: {manual_cmd}",
    }


def _install_appimage(asset_path: Path) -> Dict[str, Any]:
    os.chmod(asset_path, 0o755)
    current_appimage = os.getenv("APPIMAGE", "").strip()
    if current_appimage:
        target = Path(current_appimage)
        tmp_target = target.with_name(f".{target.name}.new")
        shutil.copy2(asset_path, tmp_target)
        os.chmod(tmp_target, 0o755)
        os.replace(tmp_target, target)
        return {
            "status": "installed",
            "path": str(target),
            "restart_required": True,
            "message": "AppImage replaced atomically. Please restart the application.",
        }
    return {
        "status": "downloaded_only",
        "path": str(asset_path),
        "message": f"AppImage downloaded and marked executable at {asset_path}",
    }


def _install_portable_tar_gz(asset_path: Path) -> Dict[str, Any]:
    extract_dir = asset_path.parent / "extracted"
    extract_dir.mkdir(parents=True, exist_ok=True)
    extract_root = extract_dir.resolve()
    with tarfile.open(asset_path, "r:gz") as tf:
        for member in tf.getmembers():
            member_path = (extract_dir / member.name).resolve()
            if not str(member_path).startswith(str(extract_root)):
                raise ValueError(f"Unsafe archive entry path: {member.name}")
        tf.extractall(extract_dir)

    portable_target = os.getenv("TPOTG_PORTABLE_DIR", "").strip()
    if portable_target:
        target_dir = Path(portable_target)
        target_dir.mkdir(parents=True, exist_ok=True)
        shutil.copytree(extract_dir, target_dir, dirs_exist_ok=True)
        return {
            "status": "installed",
            "path": str(target_dir),
            "restart_required": True,
            "message": f"Portable update installed to {target_dir}. Please restart the application.",
        }

    return {
        "status": "installed",
        "path": str(extract_dir),
        "restart_required": True,
        "message": f"Portable update downloaded, verified, and extracted to {extract_dir}.",
    }


async def install_update() -> Dict[str, Any]:
    """Downloads, verifies SHA256, and triggers platform-appropriate update installation."""
    if is_docker():
        return {
            "status": "docker_manual",
            "current_version": config.APP_VERSION,
            "message": f"Run: {DOCKER_PULL_COMMAND}",
            "command": DOCKER_PULL_COMMAND,
        }

    info = await check_for_update(force=True)
    if not info.get("update_available"):
        return {
            "status": "up_to_date",
            "current_version": config.APP_VERSION,
            "latest_version": info.get("latest_version"),
            "message": "Already running the latest version.",
        }

    asset = info.get("asset")
    if not asset or not asset.get("url"):
        return {
            "status": "no_asset",
            "current_version": config.APP_VERSION,
            "latest_version": info.get("latest_version"),
            "message": f"No compatible release asset found for {info['platform']}/{info['arch']}.",
        }

    tmp_dir = Path(tempfile.mkdtemp(prefix="tpotg_update_"))
    asset_name = Path(str(asset["name"])).name
    asset_path = tmp_dir / asset_name

    headers = {"User-Agent": f"TPotG-Updater/{config.APP_VERSION}"}
    async with httpx.AsyncClient(timeout=120.0, follow_redirects=True, headers=headers) as client:
        await _download_file(client, asset["url"], asset_path)

        sha256sums_url = info.get("sha256sums_url")
        if sha256sums_url:
            sums_resp = await client.get(sha256sums_url)
            sums_resp.raise_for_status()
            expected_hash = parse_sha256sums(sums_resp.text, asset_name)
            actual_hash = compute_sha256(asset_path)
            if not expected_hash or actual_hash != expected_hash:
                asset_path.unlink(missing_ok=True)
                raise ValueError(
                    f"SHA256 verification failed for {asset_name}: "
                    f"expected {expected_hash or '<missing>'}, got {actual_hash}"
                )

    lower_name = asset_name.lower()
    plat = info["platform"]

    if plat == "linux":
        if lower_name.endswith(".deb"):
            return _install_deb(asset_path)
        if lower_name.endswith(".appimage"):
            return _install_appimage(asset_path)
        if lower_name.endswith(".tar.gz"):
            return _install_portable_tar_gz(asset_path)
        return {
            "status": "downloaded_only",
            "path": str(asset_path),
            "command": f"tar -xzf {asset_path}",
            "message": f"Portable archive downloaded and verified at {asset_path}",
        }

    if plat == "windows":
        if lower_name.endswith(".exe"):
            flags = getattr(subprocess, "DETACHED_PROCESS", 0) | getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)
            subprocess.Popen([str(asset_path), "/SILENT"], creationflags=flags, close_fds=True)
            return {
                "status": "installing",
                "path": str(asset_path),
                "message": "Windows installer launched silently.",
            }
        return {
            "status": "downloaded_only",
            "path": str(asset_path),
            "message": f"Portable archive downloaded and verified at {asset_path}",
        }

    if plat == "darwin":
        subprocess.Popen(["open", str(asset_path)], close_fds=True, start_new_session=True)
        return {
            "status": "installing",
            "path": str(asset_path),
            "message": "Opened macOS disk image.",
        }

    return {
        "status": "downloaded_only",
        "path": str(asset_path),
        "message": f"Update downloaded to {asset_path}",
    }
