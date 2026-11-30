"""Publie ou réutilise l’image OCI de chaque composant du dépôt."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile


def source_hash(component):
    dockerfile = component["dockerfile"]
    context = component["context"]
    subprocess.run(["git", "cat-file", "-e", f"HEAD:{dockerfile}"], check=True)
    paths = [
        *component["inputs"],
        dockerfile,
        f"{dockerfile}.dockerignore",
        str(Path(context) / ".dockerignore"),
    ]
    tree = subprocess.check_output(["git", "ls-tree", "-r", "-z", "HEAD", "--", *paths])
    build = json.dumps(component, sort_keys=True).encode()
    return hashlib.sha256(build + b"\0" + tree).hexdigest()


def publish_image(repository, fingerprint, component):
    tag = f"{repository}:src-{fingerprint}"
    existing = subprocess.run(
        ["docker", "buildx", "imagetools", "inspect", "--format", "{{.Manifest.Digest}}", tag],
        capture_output=True,
        text=True,
        check=False,
    )
    if existing.returncode == 0:
        print(f"Réutilisation de {tag}", file=sys.stderr)
        digest = existing.stdout.strip()
    else:
        if not re.search(r"not found|manifest unknown|name unknown|\b404\b", existing.stderr, re.IGNORECASE):
            raise RuntimeError(f"Impossible de lire {tag}\n{existing.stderr.strip()}")
        print(f"Construction de {tag}", file=sys.stderr)
        with tempfile.TemporaryDirectory() as temporary:
            metadata = Path(temporary) / "image.json"
            subprocess.run(
                [
                    "docker", "buildx", "build", "--platform", "linux/amd64", "--push",
                    "--metadata-file", str(metadata), "--tag", tag,
                    "--file", component["dockerfile"], component["context"],
                ],
                check=True,
                stdout=sys.stderr,
            )
            digest = json.loads(metadata.read_text())["containerimage.digest"]

    if not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
        raise ValueError(f"Empreinte OCI invalide pour {tag}")
    return f"{repository}@{digest}"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--fingerprints", action="store_true")
    mode.add_argument("--publish", metavar="PREFIXE_REGISTRE")
    args = parser.parse_args()

    components = json.loads(Path("infra/service-images.json").read_text())
    for name, component in components.items():
        if not re.fullmatch(r"[a-z][a-z0-9-]*", name):
            raise ValueError(f"Nom de composant invalide : {name}")
        fingerprint = source_hash(component)
        if args.fingerprints:
            print(f"{name}={fingerprint}")
        else:
            image = publish_image(f"{args.publish}-{name}", fingerprint, component)
            env_var = name.upper().replace("-", "_") + "_IMAGE"
            print(f"{env_var}={image}")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
        sys.exit(f"Packaging OCI : {error}")
