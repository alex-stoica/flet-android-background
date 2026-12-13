import argparse
import io
import json
import os
import shutil
import tomllib
import xml.etree.ElementTree as ET
import zipfile
from importlib.metadata import version
from pathlib import Path

from flet_android_background.android import configure_android_project
from flet_cli.commands.build import Command

ROOT = Path(__file__).resolve().parent
TITLES = {
    "standalone": "Background Only",
    "combined": "Background Combined",
    "latency": "Background Latency Lab",
    "power": "Background Power Lab",
}


class AndroidBuild(Command):
    def __init__(self, parser, variant):
        super().__init__(parser)
        self.variant = variant

    def run_flutter(self):
        if self.variant == "combined":
            from flet_android_notifications.patcher import patch_android_project
            patch_android_project(self.flutter_dir)
        configure_android_project(self.flutter_dir, service_type="dataSync")
        if self.variant == "power":
            manifest = self.flutter_dir / "android/app/src/main/AndroidManifest.xml"
            tree = ET.parse(manifest)
            activity = tree.getroot().find("application/activity")
            activity.set("{http://schemas.android.com/apk/res/android}showWhenLocked", "true")
            tree.write(manifest, encoding="utf-8", xml_declaration=True)
        super().run_flutter()

    def copy_build_output(self):
        super().copy_build_output()
        apk = self.out_dir / "app-debug.apk"
        with zipfile.ZipFile(apk) as archive:
            for name in archive.namelist():
                if name.endswith((".zip", "/libpythonsitepackages.so")):
                    with zipfile.ZipFile(io.BytesIO(archive.read(name))) as contents:
                        if corrupt := contents.testzip():
                            raise ValueError(f"Corrupt APK member: {name}/{corrupt}")
        target = ROOT / "build" / f"{self.variant}.apk"
        shutil.copyfile(apk, target.with_suffix(".apk.tmp"))
        target.with_suffix(".apk.tmp").replace(target)
        print(target, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    variants = [v for v in TITLES if v in ("standalone", "combined")
                or (ROOT / "tests" / f"android_{v}" / "main.py").is_file()]
    parser.add_argument("variant", choices=variants)
    parser.add_argument("--wheel", type=Path)
    options = parser.parse_args()
    variant = options.variant
    app = ROOT / "build" / variant
    app.mkdir(parents=True, exist_ok=True)
    release = tomllib.loads((ROOT / "package/pyproject.toml").read_text())["project"]["version"]
    if variant in ("standalone", "combined"):
        source = f"INTEGRATED = {variant == 'combined'}\n" + (ROOT / "demo.py").read_text(encoding="utf-8")
        (app / "main.py").write_text(source, encoding="utf-8")
    else:
        shutil.copyfile(ROOT / "tests" / f"android_{variant}" / "main.py", app / "main.py")

    dependencies = [f'flet=={version("flet")}', f'msgpack=={version("msgpack")}']
    development = ""
    if options.wheel:
        dependencies.append(f"flet-android-background @ {options.wheel.resolve().as_uri()}")
    else:
        dependencies.append(f"flet-android-background=={release}")
        development = f'[tool.flet.dev_packages]\nflet-android-background = "{(ROOT / "package").as_posix()}"'
    if variant == "combined":
        dependencies.append(f'flet-android-notifications=={version("flet-android-notifications")}')
    (app / "pyproject.toml").write_text(f'''
[project]
name = "background-{variant}"
version = "{release}"
requires-python = ">=3.11"
dependencies = {json.dumps(dependencies)}
[tool.flet]
product = "{TITLES[variant]}"
bundle_id = "dev.alexstoica.background.{variant}"
[tool.flet.compile]
app = false
[tool.flet.app]
exclude = ["build", "generate.log"]
[tool.flet.android.gradle_properties]
"org.gradle.jvmargs" = "-Xmx1536m -XX:MaxMetaspaceSize=512m -XX:ReservedCodeCacheSize=128m"
"org.gradle.workers.max" = "2"
"org.gradle.parallel" = "false"
"kotlin.compiler.execution.strategy" = "in-process"
{development}
''', encoding="utf-8")

    os.chdir(app)
    parser = argparse.ArgumentParser()
    command = AndroidBuild(parser, variant)
    arch = ["arm64-v8a", "x86_64"] if variant in ("combined", "power") else ["arm64-v8a"]
    command.handle(parser.parse_args([
        "apk", "--arch", *arch, "--yes", "--log-format", "plain",
        "--skip-flutter-doctor", "--flutter-build-args=--debug", "-v",
    ]))
