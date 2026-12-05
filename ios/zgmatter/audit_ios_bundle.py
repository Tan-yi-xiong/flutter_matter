#!/usr/bin/env python3
"""Audit iOS app bundles and frameworks for App Store packaging failures.

The checks target the failure modes behind ITMS-90565 and the common
"do not include platform frameworks" rejection: linker-only TAPI stubs,
simulator/macOS Mach-O slices, platform framework identifiers, install-name
mismatches, and incomplete Matter/MTR renaming.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import plistlib
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Iterable

RENAME_TEXT_SUFFIXES = {".apinotes", ".h", ".modulemap"}
UNPREFIXED_MTR_RE = re.compile(r"(?<!ZG)\bMTR[A-Za-z0-9_]*")
METADATA_MATTER_RE = re.compile(
    r"(?:<Matter/|\bMatter\.framework\b|\bMatter\.xcodeproj\b|"
    r"@rpath/Matter\.framework\b|\bmodule\s+Matter\b|com\.csa\.matter)"
)
OBJC_CLASS_RE = re.compile(r"_OBJC_(?:META)?CLASS_\$_([A-Za-z0-9_]+)")
PLATFORM_FAILURE_NAMES = {"Matter.framework", "MatterSupport.framework"}


@dataclass
class Finding:
    severity: str
    code: str
    path: str
    message: str


@dataclass
class FrameworkInfo:
    path: str
    name: str = ""
    executable: str = ""
    bundle_id: str = ""
    package_type: str = ""
    supported_platforms: list[str] = field(default_factory=list)
    build_platform: str = ""
    architectures: list[str] = field(default_factory=list)
    install_name: str = ""
    sha256: str = ""
    size_bytes: int = 0
    unrenamed_objc_classes: list[str] = field(default_factory=list)


@dataclass
class AuditResult:
    target: str
    target_kind: str
    frameworks: list[FrameworkInfo] = field(default_factory=list)
    findings: list[Finding] = field(default_factory=list)

    @property
    def error_count(self) -> int:
        return sum(1 for finding in self.findings if finding.severity == "error")

    @property
    def warning_count(self) -> int:
        return sum(1 for finding in self.findings if finding.severity == "warning")


class AuditError(RuntimeError):
    pass


def add_finding(
    result: AuditResult,
    severity: str,
    code: str,
    path: Path | str,
    message: str,
) -> None:
    result.findings.append(Finding(severity, code, str(path), message))


def run_command(args: list[str]) -> subprocess.CompletedProcess[str]:
    try:
        return subprocess.run(
            args,
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
    except FileNotFoundError as exc:
        raise AuditError(f"required tool not found: {args[0]}") from exc


def xcrun(tool: str, *args: str) -> subprocess.CompletedProcess[str]:
    return run_command(["xcrun", tool, *args])


def require_xcrun_tools() -> None:
    if shutil.which("xcrun") is None:
        raise AuditError("xcrun is required; install Xcode command-line tools")
    for tool in ("file", "lipo", "nm", "otool", "vtool"):
        probe = xcrun("--find", tool)
        if probe.returncode != 0:
            raise AuditError(f"Xcode tool not found: {tool}")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def read_plist(path: Path) -> dict:
    with path.open("rb") as handle:
        value = plistlib.load(handle)
    if not isinstance(value, dict):
        raise AuditError(f"Info.plist is not a dictionary: {path}")
    return value


def command_output(proc: subprocess.CompletedProcess[str]) -> str:
    return (proc.stdout or "") + (proc.stderr or "")


def parse_architectures(lipo_output: str) -> list[str]:
    match = re.search(r"architecture(?:s)?:\s*(.+)$", lipo_output, re.MULTILINE)
    if not match:
        match = re.search(r"is architecture:\s*(.+)$", lipo_output, re.MULTILINE)
    if not match:
        return []
    return [item.strip() for item in match.group(1).split() if item.strip()]


def parse_build_platform(vtool_output: str) -> str:
    match = re.search(r"^\s*platform\s+(\S+)", vtool_output, re.MULTILINE)
    return match.group(1) if match else ""


def parse_install_name(otool_output: str) -> str:
    lines = [line.strip() for line in otool_output.splitlines() if line.strip()]
    if len(lines) < 2:
        return ""
    return lines[-1]


def parse_objc_classes(nm_output: str) -> set[str]:
    return {match.group(1) for match in OBJC_CLASS_RE.finditer(nm_output)}


def strip_comments(content: str, suffix: str) -> str:
    if suffix == ".apinotes":
        content = re.sub(r"(?m)#.*$", "", content)
    content = re.sub(r"/\*.*?\*/", "", content, flags=re.DOTALL)
    content = re.sub(r"//.*", "", content)
    return content


def framework_sort_key(path: Path) -> str:
    return str(path).lower()


def discover_frameworks(root: Path) -> list[Path]:
    if root.name.endswith(".framework"):
        return [root]
    frameworks_dir = root / "Frameworks"
    if frameworks_dir.is_dir():
        return sorted(
            (path for path in frameworks_dir.glob("*.framework") if path.is_dir()),
            key=framework_sort_key,
        )
    return sorted(
        (path for path in root.rglob("*.framework") if path.is_dir()),
        key=framework_sort_key,
    )


def scan_rename_coverage(result: AuditResult, framework: Path) -> list[str]:
    stale_names: list[str] = []
    headers_dir = framework / "Headers"
    if headers_dir.is_dir():
        for path in sorted(headers_dir.iterdir()):
            if path.name.startswith(("MTR", "Matter")):
                stale_names.append(str(path.relative_to(framework)))
                add_finding(
                    result,
                    "warning",
                    "W_STALE_PUBLIC_NAME",
                    path,
                    "public header still uses the upstream MTR/Matter filename",
                )

    for path in framework.rglob("*"):
        if not path.is_file() or path.suffix not in RENAME_TEXT_SUFFIXES:
            continue
        try:
            content = path.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue
        content = strip_comments(content, path.suffix)
        if UNPREFIXED_MTR_RE.search(content):
            stale_names.append(str(path.relative_to(framework)))
            add_finding(
                result,
                "warning",
                "W_STALE_MTR_TOKEN",
                path,
                "unprefixed MTR token remains after ZGMatter renaming",
            )
        if METADATA_MATTER_RE.search(content):
            stale_names.append(str(path.relative_to(framework)))
            add_finding(
                result,
                "warning",
                "W_STALE_MATTER_METADATA",
                path,
                "framework/module metadata still references upstream Matter names",
            )
    return sorted(set(stale_names))


def inspect_framework(result: AuditResult, framework: Path) -> FrameworkInfo:
    info = FrameworkInfo(path=str(framework), name=framework.name)
    plist_path = framework / "Info.plist"
    if not plist_path.is_file():
        add_finding(result, "error", "E_NO_INFO_PLIST", framework, "framework has no Info.plist")
        return info

    try:
        plist = read_plist(plist_path)
    except (OSError, plistlib.InvalidFileException) as exc:
        add_finding(result, "error", "E_BAD_INFO_PLIST", plist_path, str(exc))
        return info

    info.executable = str(plist.get("CFBundleExecutable", ""))
    info.bundle_id = str(plist.get("CFBundleIdentifier", ""))
    info.package_type = str(plist.get("CFBundlePackageType", ""))
    bundle_name = plist.get("CFBundleName")
    if isinstance(bundle_name, str) and bundle_name:
        info.name = bundle_name if bundle_name.endswith(".framework") else f"{bundle_name}.framework"
    supported = plist.get("CFBundleSupportedPlatforms", [])
    info.supported_platforms = [str(item) for item in supported] if isinstance(supported, list) else []

    if info.name in PLATFORM_FAILURE_NAMES:
        add_finding(
            result,
            "error",
            "E_PLATFORM_FRAMEWORK_NAME",
            framework,
            "framework name conflicts with an Apple platform framework",
        )
    if info.bundle_id.startswith("com.apple."):
        add_finding(
            result,
            "error",
            "E_PLATFORM_FRAMEWORK_ID",
            plist_path,
            f"framework uses Apple platform bundle identifier {info.bundle_id}",
        )
    if info.package_type != "FMWK":
        add_finding(
            result,
            "error",
            "E_BAD_PACKAGE_TYPE",
            plist_path,
            f"CFBundlePackageType is {info.package_type!r}, expected 'FMWK'",
        )
    if not info.supported_platforms:
        severity = "error" if info.name == "ZGMatter.framework" else "warning"
        code = "E_MISSING_SUPPORTED_PLATFORMS" if severity == "error" else "W_MISSING_SUPPORTED_PLATFORMS"
        add_finding(
            result,
            severity,
            code,
            plist_path,
            "CFBundleSupportedPlatforms is absent; validate after export if this is not a Flutter-internal framework",
        )
    elif info.supported_platforms != ["iPhoneOS"]:
        add_finding(
            result,
            "error",
            "E_BAD_SUPPORTED_PLATFORMS",
            plist_path,
            f"CFBundleSupportedPlatforms is {info.supported_platforms!r}, expected ['iPhoneOS']",
        )

    tbd_files = sorted(framework.rglob("*.tbd"))
    for path in tbd_files:
        add_finding(
            result,
            "error",
            "ITMS-90565_TBD_STUB",
            path,
            "linker-only .tbd stub is inside the framework and is not permitted in an app bundle",
        )

    for path in sorted(framework.rglob("*")):
        if path.is_file() and path.suffix in {".a", ".dylib"}:
            add_finding(
                result,
                "warning",
                "W_LINKER_ARTIFACT",
                path,
                "standalone linker artifact inside a framework may be rejected by App Store validation",
            )

    binary = framework / info.executable if info.executable else Path()
    if not info.executable or not binary.is_file():
        add_finding(
            result,
            "error",
            "E_NO_EXECUTABLE",
            framework,
            f"CFBundleExecutable {info.executable!r} is missing from the framework",
        )
        return info

    info.sha256 = sha256_file(binary)
    info.size_bytes = binary.stat().st_size
    file_probe = xcrun("file", str(binary))
    file_output = command_output(file_probe).strip()
    if file_probe.returncode != 0 or "Mach-O" not in file_output:
        add_finding(result, "error", "E_NOT_MACHO", binary, file_output or "not a Mach-O binary")
    elif "dynamically linked shared library" not in file_output:
        add_finding(
            result,
            "error",
            "E_NOT_DYNAMIC_LIBRARY",
            binary,
            f"expected a dynamic framework binary, got: {file_output}",
        )

    lipo_probe = xcrun("lipo", "-info", str(binary))
    lipo_output = command_output(lipo_probe).strip()
    info.architectures = parse_architectures(lipo_output)
    if not info.architectures:
        add_finding(result, "error", "E_UNKNOWN_ARCHITECTURES", binary, lipo_output or "no architectures found")
    elif "arm64" not in info.architectures:
        add_finding(result, "error", "E_NO_ARM64", binary, f"no arm64 slice: {lipo_output}")
    if any(arch in {"x86_64", "i386"} for arch in info.architectures):
        add_finding(result, "error", "E_SIMULATOR_ARCH", binary, f"simulator-only slice present: {lipo_output}")

    build_probe = xcrun("vtool", "-show-build", str(binary))
    build_output = command_output(build_probe).strip()
    info.build_platform = parse_build_platform(build_output)
    if not info.build_platform:
        load_commands = command_output(xcrun("otool", "-l", str(binary)))
        if "LC_VERSION_MIN_IPHONEOS" in load_commands:
            info.build_platform = "IOS_LEGACY"
        elif "LC_VERSION_MIN_MACOSX" in load_commands or "platform MACOS" in load_commands:
            info.build_platform = "MACOS"
        elif "platform IOSSIMULATOR" in load_commands:
            info.build_platform = "IOSSIMULATOR"
    if info.build_platform not in {"IOS", "IOS_LEGACY"}:
        add_finding(
            result,
            "error",
            "E_WRONG_BUILD_PLATFORM",
            binary,
            f"Mach-O build platform is {info.build_platform or 'unknown'}, expected IOS",
        )
    elif info.name == "ZGMatter.framework" and info.build_platform != "IOS":
        add_finding(
            result,
            "error",
            "E_LEGACY_BUILD_VERSION",
            binary,
            "ZGMatter.framework must carry an explicit LC_BUILD_VERSION with platform IOS",
        )

    install_probe = xcrun("otool", "-D", str(binary))
    install_output = command_output(install_probe).strip()
    info.install_name = parse_install_name(install_output)
    expected_install_name = f"@rpath/{info.name}/{info.executable}"
    if install_probe.returncode != 0 or info.install_name != expected_install_name:
        add_finding(
            result,
            "error",
            "E_INSTALL_NAME_MISMATCH",
            binary,
            f"install name is {info.install_name!r}, expected {expected_install_name!r}",
        )

    nm_probe = xcrun("nm", "-arch", "arm64", str(binary)) if "arm64" in info.architectures else xcrun("nm", str(binary))
    nm_output = command_output(nm_probe)
    objc_classes = parse_objc_classes(nm_output)
    if info.name == "ZGMatter.framework":
        info.unrenamed_objc_classes = sorted(name for name in objc_classes if name.startswith("MTR"))
    if info.name == "ZGMatter.framework" and info.unrenamed_objc_classes:
        for class_name in info.unrenamed_objc_classes:
            add_finding(
                result,
                "warning",
                "W_UNPREFIXED_OBJC_CLASS",
                binary,
                f"Objective-C class {class_name} still uses the upstream MTR prefix",
            )

    scan_rename_coverage(result, framework)
    return info


def inspect_app(result: AuditResult, app: Path) -> None:
    plist_path = app / "Info.plist"
    if not plist_path.is_file():
        add_finding(result, "error", "E_NO_APP_INFO_PLIST", app, "app has no Info.plist")
    else:
        try:
            plist = read_plist(plist_path)
            supported = plist.get("CFBundleSupportedPlatforms", [])
            supported = [str(item) for item in supported] if isinstance(supported, list) else []
            if supported and supported != ["iPhoneOS"]:
                add_finding(
                    result,
                    "error",
                    "E_BAD_APP_PLATFORMS",
                    plist_path,
                    f"app supports {supported!r}, expected ['iPhoneOS']",
                )
        except (OSError, plistlib.InvalidFileException) as exc:
            add_finding(result, "error", "E_BAD_APP_INFO_PLIST", plist_path, str(exc))

    for path in sorted(app.rglob("*.tbd")):
        add_finding(
            result,
            "error",
            "ITMS-90565_TBD_STUB",
            path,
            "linker-only .tbd stub is present in the app bundle",
        )

    frameworks = discover_frameworks(app)
    if not frameworks:
        add_finding(result, "warning", "W_NO_FRAMEWORKS", app, "no embedded frameworks found")
    for framework in frameworks:
        result.frameworks.append(inspect_framework(result, framework))

    frameworks_dir = app / "Frameworks"
    if frameworks_dir.is_dir():
        for path in sorted(frameworks_dir.glob("*")):
            if path.is_file() and path.suffix in {".dylib", ".a"}:
                add_finding(
                    result,
                    "error",
                    "E_LOOSE_LINKER_ARTIFACT",
                    path,
                    "library is embedded outside a .framework bundle",
                )


def inspect_path(path: Path) -> tuple[str, Path, tempfile.TemporaryDirectory[str] | None]:
    temporary: tempfile.TemporaryDirectory[str] | None = None
    if path.is_dir() and path.suffix == ".xcarchive":
        apps = sorted((path / "Products" / "Applications").glob("*.app"))
        if len(apps) != 1:
            raise AuditError(f"expected exactly one app in xcarchive, found {len(apps)}: {path}")
        return "xcarchive", apps[0].resolve(), temporary
    if path.is_dir() and path.suffix == ".app":
        return "app", path.resolve(), temporary
    if path.is_dir() and path.suffix == ".framework":
        return "framework", path.resolve(), temporary
    if path.is_dir() and (path / "Info.plist").is_file():
        try:
            plist = read_plist(path / "Info.plist")
        except (OSError, plistlib.InvalidFileException):
            plist = {}
        if plist.get("CFBundlePackageType") == "FMWK":
            return "framework", path.resolve(), temporary
    if path.is_file() and path.suffix == ".ipa":
        temporary = tempfile.TemporaryDirectory(prefix="ios-app-audit-")
        with zipfile.ZipFile(path) as archive:
            archive.extractall(temporary.name)
        apps = sorted(Path(temporary.name).glob("Payload/*.app"))
        if len(apps) != 1:
            raise AuditError(f"expected exactly one app in IPA, found {len(apps)}: {path}")
        return "ipa", apps[0].resolve(), temporary
    raise AuditError(f"unsupported input: {path}; expected .framework, .app, .xcarchive, or .ipa")


def audit(path: Path) -> tuple[AuditResult, tempfile.TemporaryDirectory[str] | None]:
    require_xcrun_tools()
    target_kind, inspected_path, temporary = inspect_path(path)
    result = AuditResult(target=str(path), target_kind=target_kind)
    if target_kind == "framework":
        result.frameworks.append(inspect_framework(result, inspected_path))
    else:
        inspect_app(result, inspected_path)
    return result, temporary


def relative_files(root: Path, framework: Path) -> set[str]:
    return {str(path.relative_to(framework)) for path in framework.rglob("*") if path.is_file()}


def compare_runs(old_path: Path, new_path: Path) -> dict:
    old_result, old_temp = audit(old_path)
    new_result, new_temp = audit(new_path)
    try:
        old_frameworks = {item.name: item for item in old_result.frameworks}
        new_frameworks = {item.name: item for item in new_result.frameworks}
        comparisons: list[dict] = []
        for name in sorted(set(old_frameworks) | set(new_frameworks)):
            old_framework = old_frameworks.get(name)
            new_framework = new_frameworks.get(name)
            old_fw_path = Path(old_framework.path) if old_framework else None
            new_fw_path = Path(new_framework.path) if new_framework else None
            old_files = relative_files(old_fw_path, old_fw_path) if old_fw_path and old_fw_path.is_dir() else set()
            new_files = relative_files(new_fw_path, new_fw_path) if new_fw_path and new_fw_path.is_dir() else set()
            new_errors = []
            old_warnings = []
            new_warnings = []
            if old_fw_path is not None:
                for finding in old_result.findings:
                    if finding.severity != "warning":
                        continue
                    finding_path = Path(finding.path)
                    if finding_path == old_fw_path or old_fw_path in finding_path.parents:
                        old_warnings.append(asdict(finding))
            if new_fw_path is not None:
                for finding in new_result.findings:
                    finding_path = Path(finding.path)
                    if finding_path != new_fw_path and new_fw_path not in finding_path.parents:
                        continue
                    if finding.severity == "error":
                        new_errors.append(asdict(finding))
                    elif finding.severity == "warning":
                        new_warnings.append(asdict(finding))
            comparisons.append(
                {
                    "name": name,
                    "old": asdict(old_framework) if old_framework else None,
                    "new": asdict(new_framework) if new_framework else None,
                    "added_files": sorted(new_files - old_files),
                    "removed_files": sorted(old_files - new_files),
                    "old_warnings": old_warnings,
                    "new_warnings": new_warnings,
                    "new_errors": new_errors,
                }
            )
        return {
            "old": asdict(old_result),
            "new": asdict(new_result),
            "frameworks": comparisons,
        }
    finally:
        if old_temp is not None:
            old_temp.cleanup()
        if new_temp is not None:
            new_temp.cleanup()


def print_findings(result: AuditResult) -> None:
    print(f"Target: {result.target}")
    print(f"Kind:   {result.target_kind}")
    print(f"Frameworks: {len(result.frameworks)}")
    print()
    if result.frameworks:
        print("Framework inventory")
        for item in result.frameworks:
            print(
                f"  {item.name}: platform={item.build_platform or '?'} "
                f"arches={','.join(item.architectures) or '?'} id={item.bundle_id or '?'}"
            )
            print(f"    install_name={item.install_name or '?'}")
            print(f"    sha256={item.sha256 or '?'}")
            print(f"    size_bytes={item.size_bytes}")
            if item.unrenamed_objc_classes:
                print(f"    unrenamed_objc={','.join(item.unrenamed_objc_classes)}")
        print()

    if result.findings:
        print("Findings")
        for finding in result.findings:
            print(f"  [{finding.severity.upper()}] {finding.code}: {finding.path}")
            print(f"    {finding.message}")
    else:
        print("No packaging findings.")
    print()
    print(f"Summary: {result.error_count} error(s), {result.warning_count} warning(s)")


def write_json(result: AuditResult, path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(asdict(result), indent=2) + "\n", encoding="utf-8")


def main(argv: Iterable[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)

    audit_parser = subparsers.add_parser("audit", help="audit a framework, app, xcarchive, or IPA")
    audit_parser.add_argument("path", type=Path)
    audit_parser.add_argument("--json", type=Path, help="write machine-readable findings")

    compare_parser = subparsers.add_parser("compare", help="compare two framework/app artifacts")
    compare_parser.add_argument("old", type=Path)
    compare_parser.add_argument("new", type=Path)
    compare_parser.add_argument("--json", type=Path, help="write machine-readable comparison")

    args = parser.parse_args(list(argv) if argv is not None else None)
    try:
        if args.command == "audit":
            result, temporary = audit(args.path)
            try:
                print_findings(result)
                if args.json:
                    write_json(result, args.json)
                return 1 if result.error_count else 0
            finally:
                if temporary is not None:
                    temporary.cleanup()

        comparison = compare_runs(args.old, args.new)
        if args.json:
            args.json.parent.mkdir(parents=True, exist_ok=True)
            args.json.write_text(json.dumps(comparison, indent=2) + "\n", encoding="utf-8")
        for item in comparison["frameworks"]:
            print(f"Framework: {item['name']}")
            old = item["old"]
            new = item["new"]
            if old and new:
                print(f"  sha256: {old['sha256']} -> {new['sha256']}")
                print(f"  size bytes: {old.get('size_bytes', 0)} -> {new.get('size_bytes', 0)}")
            for path in item["added_files"]:
                print(f"  added: {path}")
            for path in item["removed_files"]:
                print(f"  removed: {path}")
            for finding in item["old_warnings"]:
                print(f"  OLD WARNING {finding['code']}: {finding['path']}")
                print(f"    {finding['message']}")
            for finding in item["new_warnings"]:
                print(f"  NEW WARNING {finding['code']}: {finding['path']}")
                print(f"    {finding['message']}")
            for finding in item["new_errors"]:
                print(f"  NEW ERROR {finding['code']}: {finding['path']}")
                print(f"    {finding['message']}")
        return 0
    except (AuditError, OSError, zipfile.BadZipFile) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
