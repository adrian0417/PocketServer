#!/usr/bin/env python3
"""Resuelve y descarga dependencias Maven (Google Maven + Maven Central).

Motivo: en la VM de compilación los procesos Java no tienen salida TCP
(el daemon de Gradle y sus descargas quedan bloqueados), así que las
dependencias se descargan con curl y el APK se ensambla con las
herramientas del Android SDK (ver build-apk-manual.sh). El proyecto sigue
siendo un proyecto Gradle estándar para Android Studio.

Uso: python3 tools/resolve_deps.py <directorio-destino>
"""
import hashlib
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REPOS = [
    "https://dl.google.com/dl/android/maven2",
    "https://repo.maven.apache.org/maven2",
]
ROOTS = [
    ("androidx.core", "core-ktx", "1.15.0"),
    ("androidx.work", "work-runtime-ktx", "2.10.0"),
    ("com.squareup.okhttp3", "okhttp", "4.12.0"),
    ("com.google.mlkit", "text-recognition", "16.0.1"),
    ("com.google.mlkit", "image-labeling", "17.0.9"),
    ("com.google.zxing", "core", "3.5.3"),
    ("org.jetbrains.kotlin", "kotlin-stdlib", "2.0.21"),
    ("junit", "junit", "4.13.2"),
]
NS = {"m": "http://maven.apache.org/POM/4.0.0"}
DEST = Path(sys.argv[1] if len(sys.argv) > 1 else "build/deps")
POM_CACHE = DEST / "poms"
POM_CACHE.mkdir(parents=True, exist_ok=True)


def curl(url: str, dest: Path) -> bool:
    result = subprocess.run(
        ["curl", "-sfL", "-o", str(dest), url],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    return result.returncode == 0 and dest.exists() and dest.stat().st_size > 0


def artifact_path(group: str, artifact: str, version: str, filename: str) -> str:
    return f"{group.replace('.', '/')}/{artifact}/{version}/{filename}"


def fetch_pom(group: str, artifact: str, version: str) -> ET.Element | None:
    cache = POM_CACHE / f"{group}__{artifact}__{version}.pom"
    if not cache.exists():
        rel = artifact_path(group, artifact, version, f"{artifact}-{version}.pom")
        for repo in REPOS:
            if curl(f"{repo}/{rel}", cache):
                break
        else:
            return None
    try:
        return ET.parse(cache).getroot()
    except ET.ParseError:
        return None


def text(elem, path: str) -> str | None:
    node = elem.find(path, NS)
    return node.text.strip() if node is not None and node.text else None


def collect_properties(root, group, artifact, version, depth=0):
    props = {
        "project.groupId": group, "pom.groupId": group,
        "project.artifactId": artifact, "pom.artifactId": artifact,
        "project.version": version, "pom.version": version,
    }
    parent = root.find("m:parent", NS)
    if parent is not None and depth < 5:
        pg = text(parent, "m:groupId")
        pa = text(parent, "m:artifactId")
        pv = text(parent, "m:version")
        if pg and pa and pv:
            parent_root = fetch_pom(pg, pa, pv)
            if parent_root is not None:
                props.update(collect_properties(parent_root, pg, pa, pv, depth + 1))
                props.update(collect_managed(parent_root, props, depth + 1))
    props_node = root.find("m:properties", NS)
    if props_node is not None:
        for child in props_node:
            tag = child.tag.split("}")[-1]
            if child.text:
                props[tag] = child.text.strip()
    return props


def substitute(value: str | None, props: dict) -> str | None:
    if value is None:
        return None
    for _ in range(5):
        match = re.search(r"\$\{([^}]+)\}", value)
        if not match:
            break
        replacement = props.get(match.group(1))
        if replacement is None:
            return None
        value = value.replace(match.group(0), replacement)
    return value


def collect_managed(root, props, depth=0):
    managed = {}
    dm = root.find("m:dependencyManagement/m:dependencies", NS)
    if dm is not None:
        for dep in dm.findall("m:dependency", NS):
            g = substitute(text(dep, "m:groupId"), props)
            a = substitute(text(dep, "m:artifactId"), props)
            v = substitute(text(dep, "m:version"), props)
            if g and a and v:
                managed[(g, a)] = v
    return managed


def dependencies_of(group, artifact, version):
    root = fetch_pom(group, artifact, version)
    if root is None:
        print(f"AVISO: sin POM para {group}:{artifact}:{version}", file=sys.stderr)
        return [], "jar"
    packaging = text(root, "m:packaging") or "jar"
    props = collect_properties(root, group, artifact, version)
    managed = collect_managed(root, props)
    # dependencyManagement heredado del padre ya viene en props como tuplas no;
    # se recalcula aquí solo con el POM actual y se complementa abajo.
    deps = []
    deps_node = root.find("m:dependencies", NS)
    if deps_node is not None:
        for dep in deps_node.findall("m:dependency", NS):
            scope = text(dep, "m:scope") or "compile"
            if scope in ("test", "provided", "system"):
                continue
            if (text(dep, "m:optional") or "false") == "true":
                continue
            g = substitute(text(dep, "m:groupId"), props)
            a = substitute(text(dep, "m:artifactId"), props)
            v = substitute(text(dep, "m:version"), props) or managed.get((g, a))
            dep_type = text(dep, "m:type") or "jar"
            if dep_type == "pom":
                continue
            if v and re.fullmatch(r"\[([^,\]]+)\]", v):
                v = v[1:-1]  # rango exacto [x.y.z] de AndroidX
            if g and a and v and not v.startswith("["):
                deps.append((g, a, v))
            elif g and a:
                print(f"AVISO: versión no resuelta {g}:{a} ({v})", file=sys.stderr)
    return deps, packaging


def version_key(v: str):
    parts = re.split(r"[.\-]", v)
    key = []
    for part in parts:
        key.append((0, int(part)) if part.isdigit() else (1, part))
    return key


def main() -> int:
    resolved: dict[tuple[str, str], str] = {}
    queue = list(ROOTS)
    packaging_of: dict[tuple[str, str], str] = {}
    while queue:
        group, artifact, version = queue.pop(0)
        key = (group, artifact)
        current = resolved.get(key)
        if current and version_key(current) >= version_key(version):
            continue
        resolved[key] = version
        deps, packaging = dependencies_of(group, artifact, version)
        packaging_of[key] = packaging
        for dep in deps:
            queue.append(dep)

    DEST.mkdir(parents=True, exist_ok=True)
    manifest_lines = []
    for (group, artifact), version in sorted(resolved.items()):
        packaging = packaging_of.get((group, artifact), "jar")
        ext = "aar" if packaging == "aar" else "jar"
        filename = f"{artifact}-{version}.{ext}"
        dest = DEST / filename
        if not dest.exists():
            rel = artifact_path(group, artifact, version, filename)
            ok = False
            for repo in REPOS:
                if curl(f"{repo}/{rel}", dest):
                    # Verificar SHA-1 publicado por el repositorio.
                    sha_file = DEST / (filename + ".sha1")
                    if curl(f"{repo}/{rel}.sha1", sha_file):
                        expected = sha_file.read_text().split()[0].strip().lower()
                        actual = hashlib.sha1(dest.read_bytes()).hexdigest()
                        if expected != actual:
                            print(f"ERROR checksum {filename}", file=sys.stderr)
                            return 1
                    ok = True
                    break
            if not ok:
                print(f"ERROR descargando {group}:{artifact}:{version}", file=sys.stderr)
                return 1
        manifest_lines.append(f"{group}:{artifact}:{version} {filename}")
        print(manifest_lines[-1])
    keep = {line.split(" ", 1)[1] for line in manifest_lines}
    for stale in list(DEST.glob("*.jar")) + list(DEST.glob("*.aar")):
        if stale.name not in keep:
            stale.unlink()
    (DEST / "dependencies.txt").write_text("\n".join(manifest_lines) + "\n")
    print(f"\n{len(manifest_lines)} dependencias en {DEST}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
