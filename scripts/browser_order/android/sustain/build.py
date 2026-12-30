"""Build only the isolated resource lab. Never install a package or sign with the app's identity."""
import argparse
from hashlib import sha256
import os
from pathlib import Path
import subprocess
import zipfile
from xml.etree import ElementTree

HERE = Path(__file__).resolve().parent
ID = "org.hermesmobile.lab.sustain"
PACKET = "2b08299e6d06ceaee2f23c2654f775ce4e4ddf445253b9910e44ae79fff7b687"
RUNTIMES = {
    "x86_64": "7a564b499aa8e479f6283ff251dce55f79cbe494057cde3009088294d2ac40f9",
    "arm64-v8a": "97bfb9fc92a44855af0f209752434d635fe7028395ef838c33347b685c6edbb7",
}


def load(path, expected):
    data = path.read_bytes()
    if sha256(data).hexdigest() != expected:
        raise ValueError("Use the pinned synthetic packet and portable offline runtimes")
    return data


def build(sdk, jdk, work, packet, x86, arm):
    if work.is_relative_to(HERE.parents[3]) or (os.name == "nt" and work.drive.upper() != "E:"):
        raise ValueError("Choose fresh scratch outside the project, on E: for Windows")
    manifest = HERE / "AndroidManifest.xml"
    root = ElementTree.parse(manifest).getroot()
    if root.get("package") != ID or any("permission" in node.tag for node in root.iter()):
        raise ValueError("Unexpected package or permission")
    data = {"assets/constrained.jsonl": load(packet, PACKET)}
    for abi, path in (("x86_64", x86), ("arm64-v8a", arm)):
        data[f"lib/{abi}/libsignal_grove_llm.so"] = load(path, RUNTIMES[abi])
    work.mkdir(parents=True, exist_ok=False)
    (work / "java").mkdir()
    (work / "dex").mkdir()
    tools = sdk / "build-tools/36.0.0"
    android = sdk / "platforms/android-37.0/android.jar"
    suffix = ".exe" if os.name == "nt" else ""
    java = [jdk / f"bin/java{suffix}", f"-Djava.io.tmpdir={work}", f"-Duser.home={work}"]

    def run(*args):
        subprocess.run(args, cwd=work, check=True, env=dict(os.environ, TEMP=str(work),
                                                          TMP=str(work), TMPDIR=str(work)))

    sources = [HERE / (stem + ".java") for stem in ("TrialActivity", "Trial", "NativeLlmBindings",
                                                     "Health", "HealthTest")]
    run(jdk / f"bin/javac{suffix}", f"-J-Djava.io.tmpdir={work}", "--release", "8", "-encoding",
        "UTF-8", "-d", "java", "-cp", android, *sources)
    run(*java, "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8", "--min-api", "26",
        "--lib", android, "--output", "dex", *sorted((work / "java").rglob("*.class")))
    run(tools / f"aapt2{suffix}", "link", "-I", android, "--manifest", manifest, "-o", "base.apk")
    with zipfile.ZipFile(work / "base.apk", "a", compression=zipfile.ZIP_DEFLATED) as apk:
        apk.write(work / "dex/classes.dex", "classes.dex")
        for name, payload in data.items():
            apk.writestr(name, payload)
    run(tools / f"zipalign{suffix}", "4", "base.apk", "aligned.apk")
    # Throwaway lab signer. The public test password never protects a distribution key.
    run(jdk / f"bin/keytool{suffix}", f"-J-Djava.io.tmpdir={work}", "-genkeypair", "-alias", "demo",
        "-keystore", "disposable.p12", "-storepass", "android", "-keypass", "android",
        "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=Offline Lab", "-validity", "14")
    sign = [*java, "-jar", tools / "lib/apksigner.jar"]
    run(*sign, "sign", "--ks", "disposable.p12", "--ks-pass", "pass:android",
        "--out", "sustain.apk", "aligned.apk")
    run(*sign, "verify", "--verbose", "sustain.apk")
    run(tools / f"aapt{suffix}", "dump", "permissions", "sustain.apk")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for argument in ("sdk", "jdk", "work", "packet", "x86", "arm"):
        parser.add_argument(argument, type=Path)
    build(*(path.resolve() for path in vars(parser.parse_args()).values()))
