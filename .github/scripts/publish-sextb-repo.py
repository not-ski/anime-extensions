import argparse
import json
import os
import re
import subprocess
from pathlib import Path
from zipfile import ZipFile

APPLICATION_ICON_320_REGEX = re.compile(r"^application-icon-320:'([^']+)'", re.MULTILINE)
LANGUAGE_REGEX = re.compile(r"aniyomi-([^.]+)")
ROOT_DIR = Path(__file__).resolve().parents[2]
SOURCE_DIR = ROOT_DIR / "src" / "en" / "sextb"
INFO_FILE = SOURCE_DIR / "build" / "keiyoushi-source-info.json"


def get_aapt() -> Path:
    sdk_dir = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk_dir:
        raise RuntimeError("ANDROID_HOME or ANDROID_SDK_ROOT must point to the Android SDK")

    executable = "aapt.exe" if os.name == "nt" else "aapt"
    candidates = sorted((Path(sdk_dir) / "build-tools").glob(f"*/{executable}"))
    if not candidates:
        raise RuntimeError(f"Could not find {executable} in the Android SDK build-tools")
    return candidates[-1]


def get_apk_path(apk_arg: Path | None) -> Path:
    if apk_arg is not None:
        return apk_arg.resolve()

    apk_dir = SOURCE_DIR / "build" / "outputs" / "apk" / "release"
    apks = list(apk_dir.glob("*.apk"))
    if len(apks) != 1:
        raise RuntimeError(f"Expected one release APK in {apk_dir}, found {len(apks)}")
    return apks[0]


def legacy_language(apk_name: str, sources: list[dict]) -> str:
    language = LANGUAGE_REGEX.search(apk_name)
    if language is None:
        raise RuntimeError(f"Could not determine the APK language from {apk_name}")

    result = language.group(1)
    if len(sources) == 1:
        source_language = sources[0]["lang"]
        if source_language != result and source_language not in {"all", "other"} and result not in {"all", "other"}:
            result = source_language
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description="Publish the SEXTB Anikku extension repository files.")
    parser.add_argument("--apk", type=Path, help="APK to publish; defaults to the release APK")
    parser.add_argument("--repo-dir", type=Path, default=ROOT_DIR / "repo")
    args = parser.parse_args()

    with INFO_FILE.open(encoding="utf-8") as file:
        info = json.load(file)

    apk = get_apk_path(args.apk)
    apk_name = f"aniyomi-en.sextb-v{info['versionName']}.apk"
    apk_output = args.repo_dir / "apk" / apk_name
    icon_output = args.repo_dir / "icon" / f"{info['packageName']}.png"
    apk_output.parent.mkdir(parents=True, exist_ok=True)
    icon_output.parent.mkdir(parents=True, exist_ok=True)
    apk_output.write_bytes(apk.read_bytes())

    badging = subprocess.check_output(
        [get_aapt(), "dump", "--include-meta-data", "badging", str(apk)],
        text=True,
    )
    icon_match = APPLICATION_ICON_320_REGEX.search(badging)
    if icon_match is None:
        raise RuntimeError(f"Could not find the 320px application icon in {apk}")
    with ZipFile(apk) as archive:
        icon_output.write_bytes(archive.read(icon_match.group(1)))

    sources = info["sources"]
    entry = {
        "name": f"Aniyomi: {info['name']}",
        "pkg": info["packageName"],
        "apk": apk_name,
        "lang": legacy_language(apk_name, sources),
        "code": info["versionCode"],
        "version": info["versionName"],
        "nsfw": 1 if info["contentWarning"] > 1 else 0,
        "torrent": 1 if info["isTorrent"] else 0,
        "sources": [
            {
                "name": source["name"],
                "lang": source["lang"],
                "id": str(source["id"]),
                "baseUrl": source["baseUrl"],
            }
            for source in sources
        ],
    }

    index = args.repo_dir / "index.min.json"
    index.parent.mkdir(parents=True, exist_ok=True)
    with index.open("w", encoding="utf-8") as file:
        json.dump([entry], file, ensure_ascii=False, separators=(",", ":"))

    print(f"Published {apk_output}, {icon_output}, and {index}")


if __name__ == "__main__":
    main()
