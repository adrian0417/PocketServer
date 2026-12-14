#!/usr/bin/env python3
"""Fusiona el AndroidManifest de la app con los de las librerías AAR.

Sustituto mínimo del manifest merger de AGP para la compilación manual en la
VM (sin daemon de Gradle). Uso:
  merge_manifest.py <manifest-app> <salida> <manifest-aar>...
"""
import copy
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID = "http://schemas.android.com/apk/res/android"
TOOLS = "http://schemas.android.com/tools"
ET.register_namespace("android", ANDROID)
APP_ID = "es.redmidrive.app"


def q(name: str) -> str:
    return f"{{{ANDROID}}}{name}"


def clean(elem):
    for attr in list(elem.attrib):
        if attr.startswith(f"{{{TOOLS}}}"):
            del elem.attrib[attr]
        elif isinstance(elem.attrib[attr], str):
            elem.attrib[attr] = elem.attrib[attr].replace("${applicationId}", APP_ID)
    for child in elem:
        clean(child)


def main() -> int:
    app_manifest, output = Path(sys.argv[1]), Path(sys.argv[2])
    aar_manifests = [Path(p) for p in sys.argv[3:]]

    tree = ET.parse(app_manifest)
    root = tree.getroot()
    root.set("package", APP_ID)
    # Versión desde app/build.gradle.kts: única fuente de verdad.
    gradle = (app_manifest.parents[2] / "build.gradle.kts").read_text()
    version_code = re.search(r"versionCode\s*=\s*(\d+)", gradle).group(1)
    version_name = re.search(r'versionName\s*=\s*"([^"]+)"', gradle).group(1)
    root.set(q("versionCode"), version_code)
    root.set(q("versionName"), version_name)

    uses_sdk = ET.SubElement(root, "uses-sdk")
    uses_sdk.set(q("minSdkVersion"), "29")
    uses_sdk.set(q("targetSdkVersion"), "35")

    application = root.find("application")
    existing_permissions = {
        p.get(q("name")) for p in root.findall("uses-permission")
    }
    existing_components = {}
    for tag in ("activity", "service", "receiver", "provider"):
        for comp in application.findall(tag):
            existing_components[(tag, comp.get(q("name")))] = comp

    for aar_manifest in aar_manifests:
        lib_root = ET.parse(aar_manifest).getroot()
        for perm in lib_root.findall("uses-permission"):
            name = (perm.get(q("name")) or "").replace("${applicationId}", APP_ID)
            if name and name not in existing_permissions:
                new_perm = copy.deepcopy(perm)
                clean(new_perm)
                root.insert(list(root).index(application), new_perm)
                existing_permissions.add(name)
        for perm in lib_root.findall("permission"):
            name = (perm.get(q("name")) or "").replace("${applicationId}", APP_ID)
            if name and all(
                (p.get(q("name")) or "") != name for p in root.findall("permission")
            ):
                new_perm = copy.deepcopy(perm)
                clean(new_perm)
                root.insert(list(root).index(application), new_perm)
        lib_app = lib_root.find("application")
        if lib_app is None:
            continue
        for attr, value in lib_app.attrib.items():
            if attr.startswith(f"{{{TOOLS}}}"):
                continue
            if attr not in application.attrib:
                application.set(attr, value.replace("${applicationId}", APP_ID))
        for tag in ("activity", "service", "receiver", "provider", "meta-data"):
            for comp in lib_app.findall(tag):
                name = comp.get(q("name"))
                key = (tag, name)
                if key in existing_components:
                    # Fusionar hijos (meta-data de InitializationProvider).
                    target = existing_components[key]
                    existing_children = {
                        (c.tag, c.get(q("name"))) for c in target
                    }
                    for child in comp:
                        child_key = (child.tag, child.get(q("name")))
                        if child_key not in existing_children:
                            new_child = copy.deepcopy(child)
                            clean(new_child)
                            target.append(new_child)
                else:
                    new_comp = copy.deepcopy(comp)
                    clean(new_comp)
                    application.append(new_comp)
                    existing_components[key] = new_comp

    clean(root)
    output.parent.mkdir(parents=True, exist_ok=True)
    tree.write(output, encoding="utf-8", xml_declaration=True)
    print(f"Manifest fusionado: {output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
