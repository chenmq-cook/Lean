"""Build the Android edition with the SDK directly. No network or automatic signing."""
from argparse import ArgumentParser
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

APP = Path(__file__).resolve().parent
ROOT = APP.parent
SDK = Path(os.getenv("ANDROID_HOME", "."))
TOOLS = Path(os.getenv("BUILD_TOOLS", SDK / "build-tools/35.0.0"))
PLATFORM = Path(os.getenv("PLATFORM_JAR", SDK / "platforms/android-35/android.jar"))
DIST = Path(os.getenv("OUT_DIR", ROOT / "dist"))
NAME = "Lean-1.5.17-Android"
# This release uses only the reviewed built-in catalogs. Never package an arbitrary local data directory.
CATALOGS = {
    "foods": (2526, "17b9d359bdcf2bba5a7fb5f14797873b5ec6c8f2b3b51e90968e9f7a1c1a762d"),
    "exercises": (34, "8e5b13702c7454c2394ebefba96fd8e1bd07c98c5f2968d3c0f92a902d50ea0c"),
}
RENDERER = (
    "index.html", "android.js", "app.js", "birthday.css", "birthday.js",
    "mobile.css", "mobile.js", "picker.css", "picker.js", "style.css", "tips.js",
)
RES = ("drawable-nodpi/icon_inset.xml", "mipmap-anydpi-v26/ic_launcher.xml",
       "values/styles.xml", "values-night/styles.xml")


def run(*args):
    subprocess.run([str(v) for v in args], check=True)


def materialize(tmp):
    # Stage only explicitly reviewed assets, even if the working tree contains test exports.
    assets = tmp / "assets"
    res = tmp / "res"
    for sub in ("renderer", "assets", "data"):
        (assets / sub).mkdir(parents=True)
    for item in RES:
        (res / item).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(APP / "res" / item, res / item)
    for item in RENDERER:
        shutil.copyfile(APP / "assets/renderer" / item, assets / "renderer" / item)
    # A single reviewed, shared ledger; no duplication of the desktop calculation rules.
    shutil.copyfile(ROOT / "renderer/goals.js", assets / "renderer/goals.js")
    for item in ("LICENSE", "NOTICE.md", "assets/lean-avocado.png"):
        shutil.copyfile(ROOT / item, assets / item)
    shutil.copyfile(ROOT / "assets/lean-avocado.png", res / "drawable-nodpi/avocado.png")
    for key, (count, digest) in CATALOGS.items():
        rel = "data/" + key + ".json"
        buf = (ROOT / rel).read_bytes().replace(b"\r\n", b"\n")
        if hashlib.sha256(buf).hexdigest() != digest or len(json.loads(buf)) != count:
            raise SystemExit(f"Refusing an unreviewed catalog: {rel}")
        (assets / rel).write_bytes(buf)
    return assets, res


def build(tmp):
    assets, res = materialize(tmp)
    classes = tmp / "classes"
    classes.mkdir()
    src = APP / "java/cn/lean/journal"
    boot = os.pathsep.join(map(str, (PLATFORM, TOOLS / "core-lambda-stubs.jar")))
    run("java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-encoding", "UTF-8",
        "-source", "8", "-target", "8", "-Xlint:-options", "-bootclasspath", boot,
        "-d", classes, src / "Journal.java", src / "MainActivity.java")
    run(TOOLS / "d8", "--lib", PLATFORM, "--min-api", "26", "--output", tmp,
        *sorted(classes.rglob("*.class")))
    resources = tmp / "resources.zip"
    raw = tmp / "raw.apk"
    run(TOOLS / "aapt2", "compile", "--dir", res, "-o", resources)
    run(TOOLS / "aapt2", "link", "-o", raw, "-I", PLATFORM, "--manifest",
        APP / "AndroidManifest.xml", "-A", assets, resources)
    with ZipFile(raw, "a") as apk:
        apk.writestr(ZipInfo("classes.dex"), (tmp / "classes.dex").read_bytes(), ZIP_DEFLATED)
    result = tmp / (NAME + "-unsigned.apk")
    run(TOOLS / "zipalign", "-P", 16, 4, raw, result)
    return result, assets


def sign(unsigned):
    store = os.environ["SIGNING_STORE"]
    password = os.environ["SIGNING_PASSWORD_FILE"]
    alias = os.environ["SIGNING_ALIAS"]
    output = unsigned.with_name(NAME + ".apk")
    run(TOOLS / "apksigner", "sign", "--v2-signing-enabled", "true",
        "--v3-signing-enabled", "true", "--v4-signing-enabled", "false",
        "--ks", store, "--ks-pass", "file:" + password, "--ks-key-alias", alias,
        "--out", output, unsigned)
    run(TOOLS / "apksigner", "verify", "--verbose", "--print-certs", output)
    return output


def check(apk, assets):
    run(TOOLS / "zipalign", "-c", "-P", 16, 4, apk)
    with ZipFile(apk) as z:
        expected = {"assets/" + p.relative_to(assets).as_posix(): p
                    for p in assets.rglob("*") if p.is_file()}
        observed = {n for n in z.namelist() if n.startswith("assets/")}
        if z.testzip() or len(z.namelist()) != len(set(z.namelist())) or observed != set(expected):
            raise SystemExit("Unexpected APK contents")
        if not z.read("classes.dex").startswith(b"dex\n"):
            raise SystemExit("Invalid DEX")
        for n, p in expected.items():
            if z.read(n) != p.read_bytes():
                raise SystemExit("APK resource mismatch: " + n)


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--sign", action="store_true", help="Sign with your external keystore.")
    args = parser.parse_args()
    if args.sign:
        for k in ("SIGNING_STORE", "SIGNING_PASSWORD_FILE", "SIGNING_ALIAS"):
            if not os.getenv(k):
                parser.error("Set " + k + " before requesting a signed build.")
    DIST.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=DIST) as work:
        unsigned, assets = build(Path(work))
        apk = sign(unsigned) if args.sign else unsigned
        check(apk, assets)
        out = DIST / apk.name
        apk.replace(out)
        print(out.name, out.stat().st_size, hashlib.sha256(out.read_bytes()).hexdigest())


if __name__ == "__main__":
    main()
