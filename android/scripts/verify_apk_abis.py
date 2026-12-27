#!/usr/bin/env python3
"""Automated APK ABI & ELF native library validator for TPot.G Android APKs.

Checks every packaged `lib/<abi>/` directory inside an APK for:
  1. Required native libraries (`libtg_core.so`).
  2. Matching ELF `e_machine` header for each ABI.
  3. Required exported JNI symbols in `libtg_core.so` (nativeMintStreamToken, nativeStartServer).
  4. JSON summary output when `--json <path>` is passed.

Exits non-zero if any packaged ABI is missing a required library or has an ELF mismatch.
"""

from __future__ import annotations

import argparse
import json
import struct
import sys
import zipfile
from collections import defaultdict
from pathlib import Path

REQUIRED_LIBS = ("libtg_core.so",)

# JNI methods that must be exported from every ABI's libtg_core.so (Phase 0 revalidation).
REQUIRED_JNI_SYMBOLS = (
    "Java_com_tgpowersuite_app_core_RustCoreBridge_nativeMintStreamToken",
    "Java_com_tgpowersuite_app_core_RustCoreBridge_nativeStartServer",
)

EXPECTED_ELF_MACHINE = {
    "arm64-v8a": 183,
    "armeabi-v7a": 40,
    "x86_64": 62,
    "x86": 3,
}


def read_elf_machine(data: bytes) -> int | None:
    if len(data) < 20 or data[:4] != b"\x7fELF":
        return None
    ei_data = data[5]
    endian = "<" if ei_data == 1 else ">"
    return struct.unpack_from(f"{endian}H", data, 18)[0]


def read_elf_dynamic_symbols(data: bytes) -> set[str]:
    """Return exported (defined, non-undefined) dynamic symbol names.

    Parses ELF section headers and .dynsym/.dynstr directly so no external
    tooling (nm/readelf) is required in CI. Returns an empty set on failure;
    callers treat missing required symbols as errors (safe direction).
    """
    exported: set[str] = set()
    if len(data) < 52 or data[:4] != b"\x7fELF":
        return exported
    ei_class = data[4]  # 1=32-bit, 2=64-bit
    ei_data = data[5]
    endian = "<" if ei_data == 1 else ">"
    try:
        if ei_class == 2:
            e_shoff = struct.unpack_from(f"{endian}Q", data, 0x28)[0]
            e_shentsize = struct.unpack_from(f"{endian}H", data, 0x3A)[0]
            e_shnum = struct.unpack_from(f"{endian}H", data, 0x3C)[0]
            e_shstrndx = struct.unpack_from(f"{endian}H", data, 0x3E)[0]
            sh_fmt = f"{endian}IIQQQQIIQQ"  # 64-bit section header
        elif ei_class == 1:
            e_shoff = struct.unpack_from(f"{endian}I", data, 0x20)[0]
            e_shentsize = struct.unpack_from(f"{endian}H", data, 0x2E)[0]
            e_shnum = struct.unpack_from(f"{endian}H", data, 0x30)[0]
            e_shstrndx = struct.unpack_from(f"{endian}H", data, 0x32)[0]
            sh_fmt = f"{endian}IIIIIIIIII"  # 32-bit section header
        else:
            return exported

        if e_shoff == 0 or e_shnum == 0:
            return exported

        def sh(i: int) -> tuple:
            return struct.unpack_from(sh_fmt, data, e_shoff + i * e_shentsize)

        shstr = sh(e_shstrndx)
        shstr_data = data[shstr[4] : shstr[4] + shstr[5]]

        def cstr(buf: bytes, off: int) -> str:
            end = buf.find(b"\x00", off)
            if end < 0:
                end = len(buf)
            return buf[off:end].decode("utf-8", "replace")

        for i in range(e_shnum):
            s = sh(i)
            if s[1] != 11:  # SHT_DYNSYM
                continue
            sh_offset, sh_size, sh_link = s[4], s[5], s[6]
            strtab = sh(sh_link)
            str_data = data[strtab[4] : strtab[4] + strtab[5]]
            sym_size = 24 if ei_class == 2 else 16
            nsyms = sh_size // sym_size
            for j in range(nsyms):
                off = sh_offset + j * sym_size
                st_name, st_info, st_other, st_shndx = struct.unpack_from(
                    f"{endian}IBBH", data, off
                )
                if st_shndx == 0:  # SHN_UNDEF
                    continue
                name = cstr(str_data, st_name)
                if name:
                    exported.add(name)
    except Exception:
        pass
    return exported


def validate_apk(apk_path: Path) -> dict:
    abis: dict[str, dict[str, object]] = defaultdict(lambda: {"libs": [], "missing": [], "elf_errors": [], "missing_symbols": []})
    with zipfile.ZipFile(apk_path, "r") as zf:
        for name in sorted(zf.namelist()):
            if not name.startswith("lib/") or not name.endswith(".so"):
                continue
            parts = name.split("/")
            if len(parts) != 3:
                continue
            _, abi, so_name = parts
            abis[abi]["libs"].append(so_name)  # type: ignore[union-attr]
            if so_name in REQUIRED_LIBS:
                data = zf.read(name)
                header = data[:20]
                machine = read_elf_machine(header)
                expected = EXPECTED_ELF_MACHINE.get(abi)
                if expected is not None and machine != expected:
                    abis[abi]["elf_errors"].append(  # type: ignore[union-attr]
                        f"{so_name}: expected e_machine={expected}, got {machine}"
                    )
                exported = read_elf_dynamic_symbols(data)
                for sym in REQUIRED_JNI_SYMBOLS:
                    if sym not in exported:
                        abis[abi]["missing_symbols"].append(  # type: ignore[union-attr]
                            f"{so_name}: missing exported JNI symbol {sym}"
                        )

    errors: list[str] = []
    if not abis:
        errors.append("No native lib/<abi>/ directories found in APK")

    summary_abis: dict[str, dict[str, object]] = {}
    for abi in sorted(abis.keys()):
        libs = sorted(abis[abi]["libs"])  # type: ignore[arg-type]
        missing = [req for req in REQUIRED_LIBS if req not in libs]
        elf_errors = list(abis[abi]["elf_errors"])  # type: ignore[arg-type]
        missing_symbols = list(abis[abi]["missing_symbols"])  # type: ignore[arg-type]
        summary_abis[abi] = {
            "lib_count": len(libs),
            "has_rust_core": "libtg_core.so" in libs,
            "missing_required": missing,
            "elf_errors": elf_errors,
            "missing_symbols": missing_symbols,
        }
        if missing:
            errors.append(f"{abi}: missing required library/libraries: {', '.join(missing)}")
        for e in elf_errors:
            errors.append(f"{abi}: ELF mismatch: {e}")
        for e in missing_symbols:
            errors.append(f"{abi}: missing JNI symbol: {e}")

    return {
        "apk": str(apk_path),
        "size_bytes": apk_path.stat().st_size,
        "valid": len(errors) == 0,
        "abis": summary_abis,
        "errors": errors,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Validate APK ABIs and ELF native libraries.")
    parser.add_argument("apks", nargs="+", help="APK path(s) to validate")
    parser.add_argument("--json", dest="json_out", help="Optional path to write JSON report")
    args = parser.parse_args()

    results = [validate_apk(Path(p)) for p in args.apks]
    all_valid = all(r["valid"] for r in results)

    for r in results:
        status = "PASS" if r["valid"] else "FAIL"
        print(f"[{status}] {r['apk']} ({r['size_bytes'] / (1024 * 1024):.1f} MB)")
        for abi, info in r["abis"].items():
            mark = "OK" if not info["missing_required"] and not info["elf_errors"] and not info["missing_symbols"] else "MISSING/ERR"
            print(f"  - {abi}: {info['lib_count']} libs [{mark}] missing={info['missing_required']} elf_errors={info['elf_errors']} missing_symbols={info['missing_symbols']}")
        for err in r["errors"]:
            print(f"  ERROR: {err}")

    if args.json_out:
        out_path = Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")

    return 0 if all_valid else 1


if __name__ == "__main__":
    raise SystemExit(main())
