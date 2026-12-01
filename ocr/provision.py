"""Fetch and verify the model archives during image build."""

from concurrent.futures import ThreadPoolExecutor
from hashlib import file_digest
import json
from shutil import copyfileobj
import sys
from tarfile import open as open_archive
from tempfile import TemporaryFile
from urllib.request import urlopen

from models import MODEL_ARCHIVE_BASE, MODEL_FILES, MODEL_ROOT, MODELS


def provision(model):
    name, digest, size = model
    archive_name = f"{name}_infer"
    with TemporaryFile() as download:
        with urlopen(f"{MODEL_ARCHIVE_BASE}/{archive_name}.tar", timeout=60) as response:
            copyfileobj(response, download, length=1 << 20)
        if download.tell() != size:
            raise ValueError(f"Model archive size does not match: {name}")
        download.seek(0)
        if file_digest(download, "sha256").hexdigest() != digest:
            raise ValueError(f"Model archive failed checksum verification: {name}")
        download.seek(0)
        directory = MODEL_ROOT / name
        directory.mkdir(parents=True)
        with open_archive(fileobj=download, mode="r:") as archive:
            members = {member.name.removeprefix("./"): member for member in archive}
            for filename in MODEL_FILES:
                member = members[f"{archive_name}/{filename}"]
                if not member.isreg():
                    raise ValueError(f"Invalid model file: {name}/{filename}")
                with archive.extractfile(member) as source, (directory / filename).open("wb") as target:
                    copyfileobj(source, target, length=1 << 20)
    print(f"Provisioned {name}", flush=True)


def archive_manifest():
    return {"archives": [
        {
            "name": name,
            "url": f"{MODEL_ARCHIVE_BASE}/{name}_infer.tar",
            "sha256": digest,
            "size": size,
            "files": [
                {"archivePath": f"{name}_infer/{filename}", "destination": f"{name}/{filename}"}
                for filename in sorted(MODEL_FILES)
            ],
        }
        for name, digest, size in MODELS.values()
    ]}


if __name__ == "__main__":
    if sys.argv[1:] == ["--manifest"]:
        print(json.dumps(archive_manifest(), indent=2))
    elif len(sys.argv) == 1:
        with ThreadPoolExecutor(max_workers=4) as executor:
            list(executor.map(provision, MODELS.values()))
    else:
        raise SystemExit("Usage: provision.py [--manifest]")
