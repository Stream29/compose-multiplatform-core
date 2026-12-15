#!/usr/bin/env python3
"""Prepare and verify a self-contained, immutable Wasm leaf publication."""
import argparse
import hashlib
import json
import re
import shutil
import subprocess
import zipfile
from pathlib import Path
from xml.etree import ElementTree as ET

GROUP = "org.jetbrains.compose.ui"
LEAVES = {
    "ui": {
        "rootModule": "ui",
        "module": "ui-wasm-js",
        "patches": (
            ("semantics.patch", "ce90975d198b6a09e1633edbb0b886cdd805ca63de96038c59064a51d1013982"),
            ("webgl-recovery.patch", "fbb9576972af1adae40dcf145705c53d76c4d1212585592ce298bc3cd0afb601"),
            ("web-focus-hygiene.patch", "741c62938f1f9ba37e9d416b75e7ec58803caca8dac587c8e95a7b297f8079cb"),
        ),
        "patchedSources": (
            ("/ComposeWebSemanticsListener.kt", "ee47fa5d840930be2b3bc9ef30293caa774a872d930c4eb9c9a4496b667f84df"),
            ("/ComposeWindowInternal.web.kt", "c8a8cb0dbcfefb786440c998b1a781e39ee35644189a8a5ffe379ff2b55bd339"),
            ("/BackingDomInput.kt", "1e00f28243befb08a249f49a2b8404a6270439747d76d3193b7e3e96f022c1d2"),
            ("/WebDragAndDropManager.kt", "dba2ca460e2562fdb3d24ca9cc35cc6ea94ff541c30615d105fedcd0b9713904"),
        ),
        "noticeDir": "META-INF/androidx/compose/ui/ui",
        "klibUniqueName": "org.jetbrains.compose.ui:ui",
        "hasKotlinResources": True,
        "allowedUsages": ("kotlin-api", "kotlin-runtime", "kotlin-multiplatformresourcesjs"),
    },
    "ui-text": {
        "rootModule": "ui-text",
        "module": "ui-text-wasm-js",
        "patches": (
            ("ui-text/prepared-typeface.patch", "14c193557f17e5c03d6b2ddac762043ed4d4665faeb3bf3f16121d750870a58c"),
        ),
        "patchedSources": (
            ("/PlatformFont.skiko.kt", "e6c19a74481fdbb036193703fcee0b2b6c8034a195d57a37cf4153f760e6122e"),
        ),
        "noticeDir": "META-INF/androidx/compose/ui/ui-text",
        "klibUniqueName": "org.jetbrains.compose.ui:ui-text",
        "hasKotlinResources": False,
        "allowedUsages": ("kotlin-api", "kotlin-runtime"),
    },
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def canonical_payload_sha256(files_metadata):
    lines = "".join(
        f"{files_metadata[path]['sha256']}  {path}\n"
        for path in sorted(files_metadata)
    )
    return sha(lines.encode("utf-8"))


def encode_module(doc):
    ordered = {"formatVersion": doc["formatVersion"]}
    for key, value in doc.items():
        if key != "formatVersion":
            ordered[key] = value
    return (json.dumps(ordered, indent=2) + "\n").encode("utf-8")


def prepare(root, leaf, version):
    require(leaf in LEAVES, f"Unsupported Compose Wasm leaf: {leaf}")
    spec = LEAVES[leaf]
    module = spec["module"]
    require(re.fullmatch(r"1\.11\.1-kodex\.[0-9a-f]{12}", version), "Invalid immutable version")
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
    tree = subprocess.check_output(["git", "rev-parse", "HEAD^{tree}"], cwd=root, text=True).strip()
    require(version.endswith(commit[:12]), "Version does not identify this producer commit")
    require(not subprocess.check_output(
        ["git", "status", "--porcelain", "--untracked-files=normal"], cwd=root,
    ), "Producer must be clean")
    patch_digests = {}
    for patch_path, expected_sha in spec["patches"]:
        actual_sha = sha((root / patch_path).read_bytes())
        require(actual_sha == expected_sha, f"Patch identity changed: {patch_path}")
        patch_digests[patch_path] = actual_sha
    if len(spec["patches"]) == 1:
        combined_patch_sha = spec["patches"][0][1]
    else:
        combined_patch_sha = sha(
            "".join(f"{patch_digests[p]}  {p}\n" for p in sorted(patch_digests)).encode("utf-8")
        )

    base = Path(*GROUP.split(".")) / module / version
    source = root / "build/fork-staging" / base
    verified_root = root / "build/verified-maven"
    destination = verified_root / base
    stem = f"{module}-{version}"
    names = {f"{stem}.{suffix}" for suffix in ("pom", "module", "klib")} | {f"{stem}-sources.jar"}
    if spec["hasKotlinResources"]:
        names.add(f"{stem}-kotlin_resources.kotlin_resources.zip")
    require(source.is_dir(), f"Missing staged leaf directory: {source}")
    actual_names = {
        p.name for p in source.iterdir()
        if p.is_file() and not p.name.endswith((".md5", ".sha1", ".sha256", ".sha512", ".xml"))
    }
    require(actual_names == names, f"Unexpected publication payload for {module}: {sorted(actual_names)}")
    payload = {name: (source / name).read_bytes() for name in names}

    pom = ET.fromstring(payload[f"{stem}.pom"])
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    for field, value in (("groupId", GROUP), ("artifactId", module), ("version", version)):
        require(pom.findtext("m:" + field, namespaces=ns) == value, "Unexpected POM identity")
    for dep in pom.findall("m:dependencies/m:dependency", ns):
        require("-kodex." not in (dep.findtext("m:version", namespaces=ns) or ""),
                "POM dependency closure must remain official")

    doc = json.loads(payload[f"{stem}.module"])
    require(doc["formatVersion"] == "1.1", "Unexpected GMM version")
    require(doc["component"]["group"] == GROUP and doc["component"]["version"] == version,
            "Unexpected GMM producer")
    require(doc["component"]["module"] == spec["rootModule"], "Unexpected generated root identity")
    doc["component"]["module"] = module
    doc["component"].pop("url", None)
    doc.get("createdBy", {}).get("gradle", {}).pop("buildId", None)
    roles = set()
    allowed_names = set(names)
    if spec["hasKotlinResources"]:
        allowed_names.add(f"{spec['rootModule']}-{version}.kotlin_resources.zip")
    for variant in doc["variants"]:
        require("available-at" not in variant, "Leaf cannot redirect to an unpublished root")
        attrs = variant["attributes"]
        require(attrs["org.jetbrains.kotlin.platform.type"] == "wasm" and
                attrs["org.jetbrains.kotlin.wasm.target"] == "js", "Unexpected platform")
        usage = attrs["org.gradle.usage"]
        require(usage in spec["allowedUsages"], f"Unexpected usage for {module}: {usage}")
        category = attrs.get("org.gradle.category")
        if category == "library" and usage in ("kotlin-api", "kotlin-runtime"):
            roles.add(usage)
        elif category == "documentation":
            require(attrs.get("org.gradle.docstype") == "sources" and usage == "kotlin-runtime",
                    "Unexpected documentation variant")
            roles.add("sources")
        for item in variant["files"]:
            url = item["url"]
            require(url in names and item["name"] in allowed_names, "Unexpected artifact reference")
            data = payload[url]
            require(item["size"] == len(data), "Artifact size mismatch")
            for algorithm in ("md5", "sha1", "sha256", "sha512"):
                if algorithm in item:
                    require(item[algorithm] == hashlib.new(algorithm, data).hexdigest(),
                            "Artifact digest mismatch")
        for dependency in variant.get("dependencies", []) + variant.get("dependencyConstraints", []):
            require("-kodex." not in dependency.get("version", {}).get("requires", ""),
                    "Dependency closure must remain official")
    require(roles == {"kotlin-api", "kotlin-runtime", "sources"}, "Missing API/runtime/sources variant")

    unique_name = spec["klibUniqueName"]
    escaped_unique = unique_name.replace(":", r"\:")
    unique_pattern = re.compile(
        rf"(?m)^unique_name=(?:{re.escape(escaped_unique)}|{re.escape(unique_name)})$"
    )
    with zipfile.ZipFile(source / f"{stem}.klib") as klib:
        manifest = klib.read("default/manifest").decode("utf-8").replace("\r\n", "\n").replace("\r", "\n")
        require(unique_pattern.search(manifest) is not None, f"KLIB unique_name mismatch for {module}")
        require(re.search(r"(?m)^builtins_platform=WASM$", manifest) is not None, "Not a Wasm KLIB")

    with zipfile.ZipFile(source / f"{stem}-sources.jar") as sources:
        names_in_jar = sources.namelist()
        for suffix, expected_sha in spec["patchedSources"]:
            matched = [n for n in names_in_jar if n.endswith(suffix)]
            require(
                len(matched) == 1 and sha(sources.read(matched[0])) == expected_sha,
                f"Published patched source differs from the reviewed repair: {suffix}",
            )
        for name in ("LICENSE.txt", "KODEX-NOTICE.md"):
            require(f"{spec['noticeDir']}/{name}" in names_in_jar,
                    "Missing license or modification notice")

    payload[f"{stem}.module"] = encode_module(doc)
    if verified_root.exists():
        shutil.rmtree(verified_root)
    destination.mkdir(parents=True, exist_ok=True)
    for name, data in payload.items():
        (destination / name).write_bytes(data)

    files_metadata = {
        (base / name).as_posix(): {"size": len(data), "sha256": sha(data)}
        for name, data in sorted(payload.items())
    }
    receipt = {
        "leaf": leaf,
        "group": GROUP,
        "module": module,
        "commit": commit,
        "tree": tree,
        "version": version,
        "patchSha256": combined_patch_sha,
        "patches": patch_digests,
        "payloadSha256": canonical_payload_sha256(files_metadata),
        "files": files_metadata,
    }
    (root / "build/publication.json").write_text(json.dumps(receipt, indent=2) + "\n")
    print(json.dumps(receipt, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("command", choices=["prepare"])
    parser.add_argument("--leaf", choices=sorted(LEAVES), required=True)
    parser.add_argument("--version", required=True)
    args = parser.parse_args()
    prepare(Path(__file__).resolve().parent, args.leaf, args.version)
