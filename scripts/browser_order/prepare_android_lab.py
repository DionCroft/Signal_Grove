"""Build inputs for an opt-in, separate test-only Android app. Never edit the user's checkout."""
import argparse
import os
from pathlib import Path
from shutil import copyfile, copytree

LAB = Path(__file__).resolve().parent
ROOT = LAB.parents[1]


def stage(destination):
    dest = destination.resolve()
    if (dest.is_relative_to(ROOT) or dest.exists() or (os.name == "nt" and dest.drive.upper() != "E:")):
        raise ValueError("Select a new scratch directory outside the checkout (E: on Windows)")
    template = LAB / "android/device"
    module = (ROOT / "app/build.gradle.kts").read_text(encoding="utf8")
    start = "\ndependencies {\n"
    if module.count(start) != 1:
        raise ValueError("Check the app dependency block before staging")
    tail = module[module.index(start):]
    if ("prepareDebugKeystore" not in tail or "HERMES_RELEASE" in tail
            or "signingConfigs.create" in tail or 'getByName("release")' in tail):
        raise ValueError("Review the app build configuration before staging")
    dest.mkdir(parents=True)
    for file in ("gradlew", "gradlew.bat", "build.gradle.kts", "settings.gradle.kts", "gradle.properties",
                 "gradle/verification-metadata.xml", "gradle/wrapper/gradle-wrapper.jar",
                 "gradle/wrapper/gradle-wrapper.properties"):
        (dest / file).parent.mkdir(parents=True, exist_ok=True)
        copyfile(ROOT / file, dest / file)
    for directory in ("app/src/main/java", "app/src/main/res", "app/src/standard/kotlin"):
        copytree(ROOT / directory, dest / directory)
    app = dest / "app"
    main = app / "src/main"
    copyfile(template / "AndroidManifest.xml", main / "AndroidManifest.xml")
    copyfile(template / "browser_lab_network.xml", main / "res/xml/browser_lab_network.xml")
    test = app / "src/androidTest"
    source = test / "java/org/hermesmobile/app"
    source.mkdir(parents=True)
    copyfile(LAB / "android/BrowserGatewayWireTest.kt", source / "BrowserGatewayWireTest.kt")
    copyfile(template / "test-manifest.xml", test / "AndroidManifest.xml")
    project = (template / "build.gradle.kts").read_text(encoding="utf8") + tail
    (app / "build.gradle.kts").write_text(project, encoding="utf8", newline="\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("destination", type=Path)
    stage(parser.parse_args().destination)
