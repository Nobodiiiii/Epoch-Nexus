"""Win64 PE checks shared by the native packaging and release audits."""

import argparse
from hashlib import sha256
import json
from pathlib import Path
import struct


EXPORTS = {
    "JNI_OnLoad", "ngb_abi_version", "ngb_clock", "ngb_probe", "ngb_open_producer",
    "ngb_export_to", "ngb_open_consumer", "ngb_try_begin_write", "ngb_end_write",
    "ngb_try_begin_read", "ngb_end_read", "ngb_ack_unread", "ngb_poll_device",
    "ngb_collect_gl", "ngb_stats", "ngb_retire", "ngb_close_gl",
    "ngb_window_info", "ngb_window_transfer", "ngb_window_key",
}
USER32_IMPORTS = {
    "WindowFromDC", "GetWindowThreadProcessId", "GetWindowRect", "GetForegroundWindow",
    "GetClientRect", "ClientToScreen", "IsZoomed",
    "MonitorFromWindow", "GetMonitorInfoW", "GetWindowLongW", "SetWindowLongW",
    "IsWindowVisible", "IsIconic", "ShowWindow", "SetWindowPos", "AllowSetForegroundWindow",
    "SetForegroundWindow", "MapVirtualKeyW", "GetKeyState",
}
STATIC_IMPORTS = {
    "advapi32.dll": {"OpenProcessToken", "GetTokenInformation", "EqualSid"},
    "user32.dll": USER32_IMPORTS,
    "opengl32.dll": {"wglGetCurrentDC"},
    "kernel32.dll": {
        "LoadLibraryExW", "GetProcAddress", "QueryPerformanceCounter", "QueryPerformanceFrequency",
        "GetCurrentProcess", "GetCurrentProcessId", "GetCurrentThreadId", "OpenProcess", "GetProcessTimes", "DuplicateHandle",
        "CloseHandle", "WaitForSingleObject", "WaitForMultipleObjects", "CreateFileMappingW", "MapViewOfFile",
        "UnmapViewOfFile", "CreateEventW", "SetEvent", "TryAcquireSRWLockExclusive", "AcquireSRWLockExclusive",
        "ReleaseSRWLockExclusive", "ExitProcess", "GetStdHandle", "WriteFile",
    },
    "msvcrt.dll": {"memcpy", "memset", "memmove", "memcmp"},
}
RESOURCE = Path("META-INF/nexus-native/windows-x86_64")
DLL = "nexus_gpu_bridge.dll"


class PE:
    def __init__(self, data):
        self.data = data
        if data[:2] != b"MZ":
            raise ValueError("Invalid DOS header")
        pe, = self.read("<I", 60)
        if self.slice(pe, 4) != b"PE\0\0":
            raise ValueError("Invalid PE signature")
        machine, sections, _, _, _, opt_size, self.flags = self.read("<HHIIIHH", pe + 4)
        optional = pe + 24
        if machine != 0x8664 or self.read("<H", optional)[0] != 0x20B or opt_size < 112:
            raise ValueError("Expected AMD64 PE32+")
        self.image_base, = self.read("<Q", optional + 24)
        self.header_size, = self.read("<I", optional + 60)
        count, = self.read("<I", optional + 108)
        if count > (opt_size - 112) // 8 or not 1 <= sections <= 96:
            raise ValueError("Invalid PE directory or section table")
        self.directories = [self.read("<II", optional + 112 + 8 * i) for i in range(count)]
        self.sections = []
        for i in range(sections):
            section = optional + opt_size + 40 * i
            _, address, raw_size, raw = self.read("<IIII", section + 8)
            self.slice(raw, raw_size)
            self.sections.append((address, raw_size, raw))

    def slice(self, offset, size):
        if not 0 <= offset <= len(self.data) or not 0 <= size <= len(self.data) - offset:
            raise ValueError("PE field lies outside the file")
        return self.data[offset:offset + size]

    def read(self, layout, offset):
        return struct.unpack(layout, self.slice(offset, struct.calcsize(layout)))

    def offset(self, rva, bytes_=1):
        if 0 < rva < self.header_size and bytes_ <= self.header_size - rva:
            self.slice(rva, bytes_)
            return rva
        for address, size, raw in self.sections:
            if address <= rva < address + size and bytes_ <= address + size - rva:
                return raw + rva - address
        raise ValueError(f"Unmapped PE RVA 0x{rva:x}")

    def name(self, rva):
        start = self.offset(rva)
        end = self.data.find(b"\0", start, start + 512)
        if end <= start or self.offset(rva, end - start + 1) != start:
            raise ValueError("Invalid PE name")
        return self.data[start:end].decode("ascii")

    def directory(self, index):
        return self.directories[index] if index < len(self.directories) else (0, 0)

    def exports(self):
        rva, size = self.directory(0)
        if not rva or size < 40:
            raise ValueError("PE export directory is absent")
        functions, names, addresses, strings, ordinals = self.read("<IIIII", self.offset(rva, 40) + 20)
        if not 1 <= names <= functions <= 65536:
            raise ValueError("Invalid PE export count")
        targets = self.read(f"<{functions}I", self.offset(addresses, functions * 4))
        indices = self.read(f"<{names}H", self.offset(ordinals, names * 2))
        name_rvas = self.read(f"<{names}I", self.offset(strings, names * 4))
        result = {}
        for name_rva, ordinal in zip(name_rvas, indices):
            name = self.name(name_rva)
            if ordinal >= functions or name in result or not targets[ordinal]:
                raise ValueError("Invalid named PE export")
            result[name] = (ordinal, rva <= targets[ordinal] < rva + size)
        return functions, result

    def imports(self, delay=False):
        rva, size = self.directory(13 if delay else 1)
        if not rva and not size:
            return {}
        layout = "<8I" if delay else "<5I"
        stride = struct.calcsize(layout)
        if not rva or not stride <= size <= 65536:
            raise ValueError("Invalid PE import directory")
        table = self.offset(rva, size)
        libraries = {}
        for delta in range(0, size - stride + 1, stride):
            entry = self.read(layout, table + delta)
            if not any(entry):
                return libraries
            name = entry[1] if delay else entry[3]
            lookup = entry[4] if delay else entry[0] or entry[4]
            if delay and not (entry[0] & 1):
                name -= self.image_base
                lookup -= self.image_base
            dll = self.name(name).lower()
            if dll in libraries:
                raise ValueError("Repeated PE import descriptor")
            symbols = set()
            for index in range(512):
                thunk, = self.read("<Q", self.offset(lookup + index * 8, 8))
                if not thunk:
                    break
                if thunk & (1 << 63):
                    raise ValueError("Ordinal imports are forbidden")
                symbols.add(self.name(thunk + 2))
            else:
                raise ValueError("Unterminated PE import names")
            libraries[dll] = symbols
        raise ValueError("Unterminated PE import directory")


def validate_dll(data):
    if len(data) > 512 * 1024:
        raise ValueError("Nexus GPU bridge exceeds its release budget")
    image = PE(data)
    if not image.flags & 0x2000:
        raise ValueError("GPU bridge is not a DLL")
    count, exports = image.exports()
    if (count != len(EXPORTS) or set(exports) != EXPORTS or len({ordinal for ordinal, _ in exports.values()}) != count
            or any(forwarded for _, forwarded in exports.values())):
        raise ValueError(f"Unexpected GPU bridge exports: {sorted(exports)}")
    imported, delayed = image.imports(), image.imports(delay=True)
    if delayed:
        raise ValueError("GPU bridge delay imports are forbidden")
    for dll, symbols in imported.items():
        if dll not in STATIC_IMPORTS or symbols - STATIC_IMPORTS[dll]:
            raise ValueError(f"Unexpected GPU bridge imports from {dll}: {sorted(symbols - STATIC_IMPORTS.get(dll, set()))}")
    if imported.get("user32.dll") != USER32_IMPORTS or imported.get("opengl32.dll") != {"wglGetCurrentDC"}:
        raise ValueError("Unexpected Win32 window ABI imports")
    return imported, delayed


def manifest(data):
    return {"abi": 2, "arch": "windows-x86_64", "sha256": sha256(data).hexdigest(), "size": len(data)}


def manifest_bytes(data):
    return (json.dumps(manifest(data), sort_keys=True, separators=(",", ":")) + "\n").encode("ascii")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    actions = parser.add_subparsers(dest="action", required=True)
    imports = actions.add_parser("import-def")
    imports.add_argument("system_dll", type=Path)
    imports.add_argument("output", type=Path)
    imports.add_argument("symbols", nargs="+")
    package = actions.add_parser("package")
    package.add_argument("dll", type=Path)
    package.add_argument("package", type=Path)
    args = parser.parse_args()
    if args.action == "import-def":
        allowed = STATIC_IMPORTS.get(args.system_dll.name.lower(), set())
        if set(args.symbols) - allowed:
            raise ValueError("Unexpected system import library symbols")
        _, names = PE(args.system_dll.read_bytes()).exports()
        if set(args.symbols) - names.keys():
            raise ValueError(f"System DLL lacks exports: {set(args.symbols) - names.keys()}")
        text = "LIBRARY " + args.system_dll.name + "\nEXPORTS\n    " + "\n    ".join(args.symbols) + "\n"
        if not args.output.is_file() or args.output.read_text(encoding="ascii") != text:
            args.output.write_text(text, encoding="ascii")
    else:
        data = args.dll.read_bytes()
        ordinary, delay = validate_dll(data)
        directory = args.package / RESOURCE
        directory.mkdir(parents=True, exist_ok=True)
        (directory / DLL).write_bytes(data)
        (directory / "manifest.json").write_bytes(manifest_bytes(data))
        print(f"Win64 PE32+ DLL {len(data)} bytes SHA-256={manifest(data)['sha256']}")
        print(f"  {len(EXPORTS)} named exports; imports={','.join(sorted(ordinary))}; delay imports={','.join(sorted(delay)) or 'none'}")
