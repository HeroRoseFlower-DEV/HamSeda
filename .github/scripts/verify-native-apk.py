#!/usr/bin/env python3
"""Verify all packaged native ELFs, four ABI coverage, 16 KiB alignment and APK size."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import struct
import zipfile
from pathlib import Path

PAGE_SIZE = 16 * 1024
JNI_LIBRARY = "libhamseda_opus_jni.so"
ABIS = {
    "arm64-v8a": (183, 64, "AArch64"),
    "armeabi-v7a": (40, 32, "ARM"),
    "x86_64": (62, 64, "x86-64"),
    "x86": (3, 32, "Intel 80386"),
}


def fail(message: str) -> None:
    raise SystemExit(f"ERROR: {message}")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def inspect_elf(data: bytes, name: str, abi: str) -> dict:
    if len(data) < 64 or data[:4] != b"\x7fELF":
        fail(f"{name} is not a valid ELF shared library")
    elf_class, encoding = data[4], data[5]
    if elf_class not in (1, 2) or encoding not in (1, 2):
        fail(f"{name} has unsupported ELF class or endianness")
    bits = 32 if elf_class == 1 else 64
    endian = "<" if encoding == 1 else ">"
    expected_machine, expected_bits, machine_name = ABIS[abi]
    if bits != expected_bits:
        fail(f"{name}: expected ELF{expected_bits}, found ELF{bits}")
    machine = struct.unpack_from(endian + "H", data, 18)[0]
    if machine != expected_machine:
        fail(f"{name}: expected {machine_name} e_machine={expected_machine}, got {machine}")

    if bits == 64:
        phoff = struct.unpack_from(endian + "Q", data, 32)[0]
        phentsize = struct.unpack_from(endian + "H", data, 54)[0]
        phnum = struct.unpack_from(endian + "H", data, 56)[0]
        phfmt = endian + "IIQQQQQQ"
    else:
        phoff = struct.unpack_from(endian + "I", data, 28)[0]
        phentsize = struct.unpack_from(endian + "H", data, 42)[0]
        phnum = struct.unpack_from(endian + "H", data, 44)[0]
        phfmt = endian + "IIIIIIII"

    minimum_size = struct.calcsize(phfmt)
    if phentsize < minimum_size or phnum == 0:
        fail(f"{name}: missing or malformed ELF program headers")

    alignments = []
    for index in range(phnum):
        offset = phoff + index * phentsize
        if offset + minimum_size > len(data):
            fail(f"{name}: truncated ELF program header table")
        values = struct.unpack_from(phfmt, data, offset)
        if bits == 64:
            p_type, _flags, p_offset, p_vaddr, _paddr, _filesz, _memsz, p_align = values
        else:
            p_type, p_offset, p_vaddr, _paddr, _filesz, _memsz, _flags, p_align = values
        if p_type != 1:  # PT_LOAD
            continue
        if p_align < PAGE_SIZE or p_align % PAGE_SIZE:
            fail(f"{name}: PT_LOAD #{len(alignments)+1} has p_align=0x{p_align:x}, below 16 KiB")
        if (p_offset - p_vaddr) % PAGE_SIZE:
            fail(f"{name}: PT_LOAD #{len(alignments)+1} violates 16 KiB offset/address congruence")
        alignments.append(p_align)

    if not alignments:
        fail(f"{name}: no PT_LOAD segments found")
    return {"elf_bits": bits, "machine": machine_name, "load_segments": len(alignments),
            "minimum_load_alignment": min(alignments)}


def zip_data_offset(apk: Path, info: zipfile.ZipInfo) -> int:
    with apk.open("rb") as stream:
        stream.seek(info.header_offset)
        header = stream.read(30)
    if len(header) != 30 or header[:4] != b"PK\x03\x04":
        fail(f"Invalid local ZIP header for {info.filename}")
    filename_len, extra_len = struct.unpack_from("<HH", header, 26)
    return info.header_offset + 30 + filename_len + extra_len


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--report", type=Path)
    parser.add_argument("--cmake", default="unknown")
    parser.add_argument("--ndk", default="unknown")
    args = parser.parse_args()

    apk = args.apk.resolve()
    if not apk.is_file() or not apk.stat().st_size:
        fail(f"APK missing or empty: {apk}")

    libraries: dict[str, dict[str, dict]] = {}
    with zipfile.ZipFile(apk) as archive:
        for info in archive.infolist():
            parts = info.filename.split("/")
            if len(parts) != 3 or parts[0] != "lib" or not parts[2].endswith(".so"):
                continue
            _, abi, libname = parts
            if abi not in ABIS:
                fail(f"Unexpected native ABI: {abi} ({info.filename})")
            payload = archive.read(info)
            elf = inspect_elf(payload, info.filename, abi)
            data_offset = zip_data_offset(apk, info)
            zip_aligned = info.compress_type != zipfile.ZIP_STORED or data_offset % PAGE_SIZE == 0
            if not zip_aligned:
                fail(f"{info.filename}: uncompressed ZIP data offset {data_offset} is not 16 KiB aligned")
            libraries.setdefault(abi, {})[libname] = {
                "bytes": info.file_size,
                "compression": "stored" if info.compress_type == zipfile.ZIP_STORED else "compressed",
                "zip_data_offset": data_offset,
                "zip_16k_aligned": zip_aligned,
                **elf,
            }

    if set(libraries) != set(ABIS):
        fail(f"APK ABI mismatch; expected {sorted(ABIS)}, found {sorted(libraries)}")

    by_abi = {}
    for abi in sorted(ABIS):
        if JNI_LIBRARY not in libraries[abi]:
            fail(f"Missing {JNI_LIBRARY} for {abi}")
        by_abi[abi] = {
            "jni_bytes": libraries[abi][JNI_LIBRARY]["bytes"],
            "all_native_bytes": sum(item["bytes"] for item in libraries[abi].values()),
            "libraries": libraries[abi],
        }

    size = apk.stat().st_size
    result = {
        "apk": {"file_name": apk.name, "size_bytes": size,
                "size_mib": round(size / (1024 * 1024), 3), "sha256": sha256_file(apk)},
        "cmake": args.cmake, "ndk": args.ndk, "page_size_bytes": PAGE_SIZE,
        "native_library_count": sum(len(value) for value in libraries.values()),
        "native_total_bytes": sum(value["all_native_bytes"] for value in by_abi.values()),
        "abis": by_abi,
    }

    baseline = None
    if args.baseline:
        baseline = json.loads(args.baseline.read_text(encoding="utf-8"))
        before = int(baseline["apk"]["size_bytes"])
        delta = size - before
        result["baseline_comparison"] = {
            "baseline_cmake": baseline["cmake"],
            "baseline_apk_size_bytes": before,
            "apk_size_delta_bytes": delta,
            "apk_size_delta_percent": round(delta / before * 100, 3),
            "abi_native_size_deltas": {
                abi: by_abi[abi]["all_native_bytes"] - int(baseline["abis"][abi]["all_native_bytes"])
                for abi in sorted(ABIS)
            },
        }

    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(result, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    lines = [
        "### Native APK verification",
        f"- CMake: `{args.cmake}`; NDK: `{args.ndk}`.",
        f"- APK: `{apk.name}` — {size:,} bytes ({size / (1024 * 1024):.3f} MiB).",
        f"- SHA-256: `{result['apk']['sha256']}`.",
        f"- Verified {result['native_library_count']} ELF shared objects across all four ABIs.",
        "- Every PT_LOAD segment has at least 16 KiB alignment; uncompressed .so ZIP payloads are 16 KiB aligned.",
        "", "| ABI | JNI library | All native libraries |", "|---|---:|---:|",
    ]
    for abi, row in by_abi.items():
        lines.append(f"| `{abi}` | {row['jni_bytes']:,} B | {row['all_native_bytes']:,} B |")
    if baseline:
        comp = result["baseline_comparison"]
        delta = comp["apk_size_delta_bytes"]
        sign = "+" if delta > 0 else ""
        lines.extend(["", f"**APK size vs CMake {comp['baseline_cmake']} baseline:** "
                       f"{sign}{delta:,} bytes ({sign}{comp['apk_size_delta_percent']:.3f}%).",
                       "", "| ABI | Native library size delta |", "|---|---:|"])
        for abi, change in comp["abi_native_size_deltas"].items():
            lines.append(f"| `{abi}` | {'+' if change > 0 else ''}{change:,} B |")
    summary = "\n".join(lines) + "\n"
    print(summary, end="")
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
            stream.write(summary)


if __name__ == "__main__":
    main()
