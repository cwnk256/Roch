"""Run and score Roch reports on isolated loopback services.

validate-corpus checks the bundled synthetic fixtures, source positions and SHA-256 offline.
Run each revision separately: run --variant baseline --api URL --output DIR --retrieval-log PATH.
Compare them with compare-revisions --before-output BEFORE --output AFTER. The public profile
requires all labelled facts, comparison reasons and mandatory probes. Each missing probe gets one
targeted generation per ordinary task. Unexercised replays remain pending. summary scores one revision.

Use --profile historical with the original expanded, long and real corpora and historical thresholds.
Existing --corpus expanded=DIR, long=DIR, real=DIR and exam-check=DIR arguments select that profile
automatically. With full-v2 vs full-v2 also pass --latency-reference-output and both XML proof paths.
Keep raw reports, indexes and retrieval logs under ignored output directories.
"""

import argparse
import hashlib
import json
import mimetypes
import os
import re
import time
import uuid
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


ROOT = Path(__file__).resolve().parents[1]
VARIANTS = ("baseline", "hybrid-only", "question-split", "full")
ANCHORED_VARIANT = "full-v2"
EXAM_CORPUS = "exam-check"
PUBLIC = "public"
PUBLIC_CORPUS = ROOT / "rag/src/test/resources/traceability"
HISTORICAL_CORPORA = {
    "expanded": ROOT / "logs/model-benchmark-20261124-163206",
    "long": ROOT / "logs/long-benchmark-20261124-164748",
    "real": ROOT / "logs/real-pdf-benchmark-20261124-170558",
}
ENDPOINTS = {".txt": "", ".pdf": "/pdf", ".docx": "/word", ".xlsx": "/excel"}


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def save_json(path, value):
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary.replace(path)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def require_local(url):
    target = urlsplit(url)
    if (target.scheme not in ("http", "https") or target.hostname not in ("localhost", "127.0.0.1", "::1")
            or target.username or target.password or target.query or target.fragment):
        raise ValueError("The benchmark accepts only loopback service URLs")
    return url.rstrip("/")


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        return None


class LocalApi:
    def __init__(self, url, *, desktop_session=False):
        self.url = require_local(url)
        self.opener = build_opener(ProxyHandler({}), NoRedirect())
        if desktop_session:
            token = os.environ.get("ROCH_DESKTOP_TOKEN", "")
            if not re.fullmatch(r"[A-Za-z0-9_-]+", token):
                raise ValueError("Set ROCH_DESKTOP_TOKEN to the session provisioned for the isolated QA backend.")
            parts = urlsplit(self.url)
            self.opener.addheaders += [("Origin", f"{parts.scheme}://{parts.netloc}"), ("Cookie", "roch_desktop=" + token)]

    def transfer(self, path, method="GET", body=None, media="application/json"):
        if isinstance(body, dict):
            body = json.dumps(body, ensure_ascii=False).encode()
        request = Request(self.url + path, data=body, method=method, headers={"Content-Type": media})
        with self.opener.open(request, timeout=240) as response:
            return response.read()

    def json(self, path, method="GET", body=None, media="application/json"):
        return json.loads(self.transfer(path, method, body, media))


def load_gold(corpus):
    gold_path = corpus / "gold.json"
    if not gold_path.is_file():
        raise ValueError(f"Missing frozen gold.json in {corpus}. Supply the historical corpora or use --profile public.")
    expected = (corpus / "gold.sha256").read_text(encoding="utf-8-sig").strip()
    if sha256(gold_path.read_bytes()) != expected:
        raise ValueError(f"Frozen answer file failed its hash check: {gold_path}")
    return read_json(gold_path)


def fixture_path(corpus, gold, filename):
    if not filename or Path(filename).name != filename:
        raise ValueError(f"Invalid fixture name: {filename!r}")
    relative = Path(gold.get("fixturePaths", {}).get(filename, f"fixtures/{filename}"))
    path = (corpus / relative).resolve()
    if relative.is_absolute() or not path.is_relative_to(corpus.resolve()) or path.name != filename:
        raise ValueError(f"Invalid path for fixture {filename}")
    return path


def controlled_request(payload, probe):
    section = payload["sections"][0]
    prompt = f"1. 请逐字列出待核验陈述「{probe['claim']}」，根据所选资料判断其支持程度并说明原文依据。"
    return {**payload, "sections": [{**section, "instruction": prompt}]}


def load_indexed_document(api, path, digest, reuse_index=False):
    binary = path.read_bytes()
    if sha256(binary) != digest:
        raise ValueError(f"Frozen fixture failed its hash check: {path.name}")
    document_id = hashlib.md5(binary).hexdigest()
    if not reuse_index:
        boundary = uuid.uuid4().hex
        media = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
        header = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{path.name}"\r\n'
                  f"Content-Type: {media}\r\n\r\n")
        body = header.encode() + binary + f"\r\n--{boundary}--\r\n".encode()
        result = api.json("/documents" + ENDPOINTS[path.suffix], "POST", body, f"multipart/form-data; boundary={boundary}")
        if document_id != result["md5"]:
            raise ValueError(f"Indexed document ID does not match fixture: {path.name}")
    if api.transfer(f"/documents/{document_id}/file") != binary:
        raise ValueError(f"Original round trip does not match fixture: {path.name}")
    chunks = []
    while True:
        page = api.json(f"/documents/{document_id}/chunks?size=50&page={len(chunks) // 50}")
        chunks.extend(page["content"])
        if len(chunks) == page["total"] and chunks:
            break
        if not page["content"] or len(chunks) > page["total"] or len(chunks) % 50:
            raise ValueError(f"Invalid chunk pagination: {path.name}")
    if len({chunk["chunkId"] for chunk in chunks}) != len(chunks):
        raise ValueError(f"Duplicate indexed chunks: {path.name}")
    return {"id": document_id, "sha256": digest, "chunks": chunks}


def make_request(case, documents, templates):
    task_type = case["type"]
    template = templates[task_type]
    payload = {"type": task_type, "documentIds": [documents[name]["id"] for name in case["documents"]],
               "instruction": case["instruction"], "templateId": template["templateId"],
               "templateVersion": template["templateVersion"]}
    if task_type == "COMPARE":
        payload["comparisonDimensions"] = case["dimensions"]
        if case.get("section"):
            payload["sections"] = [{"sectionId": "matrix", "instruction": case["section"]}]
    else:
        payload["sections"] = [{"sectionId": "findings"}]
        if case.get("section"):
            payload["sections"][0]["instruction"] = case["section"]
    return payload


def check_strategy(response, expected):
    plan = (response.get("configuration") or {}).get("retrieval") or {}
    if plan.get("strategy", "baseline") != expected:
        raise ValueError(f"Unexpected retrieval strategy for task {response.get('taskId')}: {plan.get('strategy')!r}")


def run_case(api, directory, payload, expect_model, expected_strategy, timeout):
    directory.mkdir(parents=True, exist_ok=True)
    terminal = directory / "outcome.json"
    submitted = directory / "submission.json"
    saved_request = directory / "request.json"
    if (terminal.exists() or submitted.exists() or saved_request.exists()) and (
            not saved_request.is_file() or read_json(saved_request) != payload):
        raise ValueError(f"Saved request differs from requested task in {directory}")
    if terminal.exists():
        return
    resumed = submitted.exists()
    if resumed:
        submission = read_json(submitted)
    else:
        save_json(directory / "request.json", payload)
        started = time.time()
        result = api.json("/document-tasks", "POST", payload)
        submission = {"taskId": result["taskId"], "startedEpoch": started}
        save_json(submitted, submission)
    task_id = submission["taskId"]
    endpoint = f"/document-tasks/{task_id}"
    print("STARTED", directory.name, task_id, flush=True)
    deadline = submission["startedEpoch"] + timeout
    while True:
        state = api.json(endpoint)
        check_strategy(state, expected_strategy)
        status = state["status"]
        if status in ("COMPLETED", "FAILED"):
            elapsed = time.time() - submission["startedEpoch"]
            save_json(directory / "state.json", state)
            if status == "COMPLETED":
                report = api.json(endpoint + "/result")
                check_strategy(report, expected_strategy)
                model = (report.get("configuration") or {}).get("model")
                if model != expect_model or report["schemaVersion"] != "v2":
                    raise ValueError(f"Unexpected running model or report schema for {task_id}")
                artifact = api.transfer(endpoint + "/file")
                if not artifact.startswith(b"%PDF"):
                    raise ValueError(f"Missing PDF export for {task_id}")
                (directory / "report.pdf").write_bytes(artifact)
                save_json(directory / "report.json", report)
            save_json(terminal, {"taskId": task_id, "status": status, "seconds": round(elapsed, 3),
                                 "timingReliable": not resumed})
            print(status, directory.name, f"{elapsed:.1f}s", flush=True)
            return
        if time.time() >= deadline:
            raise TimeoutError(f"Task {task_id} still active. Resolve it on the isolated instance before continuing.")
        time.sleep(3)


def collect_log(path, destination, task_ids):
    if path is None or not path.exists():
        return
    if path.resolve() == destination.resolve():
        raise ValueError("Keep the application log and the benchmark output in separate files")
    event_fields = ("taskId", "section", "batch", "question", "phase", "outcome", "candidateCount", "elapsedMillis")
    span_fields = ("chunkId", "documentId", "pageStart", "pageEnd", "characters", "start", "question", "evidenceId")

    def events_by_task(source):
        events = {}
        if source.is_file():
            with source.open("rb") as stream:
                for line in stream:
                    if not line.endswith(b"\n") or not line.strip():
                        continue  # The application may still be writing the last record.
                    record = json.loads(line)
                    task_id = record.get("taskId")
                    if task_id not in task_ids:
                        continue
                    event = {key: record[key] for key in event_fields if key in record}
                    event["selected"] = [{key: span[key] for key in span_fields if key in span}
                                         for span in record.get("selected", [])]
                    events.setdefault(task_id, []).append(event)
        return events

    combined = events_by_task(destination)
    for task_id, recent in events_by_task(path).items():
        earlier = combined.get(task_id, [])
        if earlier[:len(recent)] == recent:
            continue
        overlap = min(len(earlier), len(recent))
        while overlap and earlier[-overlap:] != recent[:overlap]:
            overlap -= 1
        combined[task_id] = earlier + recent[overlap:]
    temporary = destination.with_suffix(".tmp")
    with temporary.open("w", encoding="utf-8", newline="\n") as output:
        for events in combined.values():
            for event in events:
                output.write(json.dumps(event, ensure_ascii=False) + "\n")
    temporary.replace(destination)


def run(args, corpora):
    from trace_report_public import run_missing_probes
    from trace_report_release_score import Sources
    directory = args.output / args.variant
    directory.mkdir(parents=True, exist_ok=True)
    api = LocalApi(args.api, desktop_session=args.desktop_session)
    models = LocalApi(args.model_api).json("/models")
    if args.model not in {model["id"] for model in models["data"]}:
        raise ValueError(f"Requested model not found on the isolated model service: {args.model}")
    manifests = {name: load_gold(path) for name, path in corpora.items()}
    configuration = {"model": args.model, "embedding": args.embedding, "variant": args.variant,
                     "goldHashes": {name: sha256((path / "gold.json").read_bytes()) for name, path in corpora.items()}}
    if args.embedding not in {model["id"] for model in models["data"]}:
        raise ValueError(f"Requested embedding model not found on the isolated model service: {args.embedding}")
    if args.revision:
        configuration["revision"] = args.revision
    metadata = directory / "run.json"
    if metadata.exists() and read_json(metadata) != configuration:
        raise ValueError(f"Cannot mix configurations in {directory}")
    save_json(metadata, configuration)
    templates = {item["type"]: item for item in api.json("/document-tasks/templates")}
    known_cases = {f"{name}/{case['id']}" for name, gold in manifests.items() for case in gold["runs"]}
    requested = set(args.cases or known_cases)
    if requested - known_cases:
        raise ValueError(f"Unknown benchmark cases: {', '.join(sorted(requested - known_cases))}")
    for name, gold in manifests.items():
        cases = [case for case in gold["runs"] if f"{name}/{case['id']}" in requested]
        if not cases:
            continue
        corpus_output = directory / name
        corpus_output.mkdir(exist_ok=True)
        registry = corpus_output / "documents.json"
        documents = read_json(registry) if registry.exists() else {}
        required = {document for case in cases for document in case["documents"]}
        for document in sorted(required):
            indexed = load_indexed_document(api, fixture_path(corpora[name], gold, document),
                                            gold["sha256"][document], args.reuse_index)
            if document in documents and documents[document] != indexed:
                raise ValueError(f"Index snapshot changed for {document}; use a new output directory")
            documents[document] = indexed
        save_json(registry, documents)
        sources = Sources(documents, corpora[name], gold) if name == PUBLIC else None
        for repetition in range(1, args.repetitions + 1):
            for case in cases:
                try:
                    task_dir = corpus_output / str(repetition) / case["id"]
                    payload = make_request(case, documents, templates)
                    run_case(api, task_dir, payload, args.model, args.variant, args.timeout)
                    if sources is not None and case.get("probes"):
                        run_missing_probes(api, task_dir, case, sources, payload, args)
                finally:
                    if args.retrieval_log:
                        task_ids = {read_json(path)["taskId"] for path in directory.rglob("submission.json")}
                        collect_log(args.retrieval_log, directory / "retrieval.jsonl", task_ids)


def parse_corpora(values, profile=None):
    overrides = {}
    for value in values:
        name, separator, directory = value.partition("=")
        if not separator or not directory or name not in (PUBLIC, *HISTORICAL_CORPORA, EXAM_CORPUS):
            raise ValueError("Use --corpus public=DIR or a historical expanded/long/real/exam-check=DIR")
        if name in overrides:
            raise ValueError(f"Duplicate --corpus for {name}")
        overrides[name] = Path(directory)
    if profile is None:
        profile = "historical" if overrides.keys() - {PUBLIC} else PUBLIC
    allowed = {PUBLIC} if profile == PUBLIC else {*HISTORICAL_CORPORA, EXAM_CORPUS}
    if overrides.keys() - allowed:
        raise ValueError(f"Corpus overrides do not belong to the {profile} profile")
    return {**({PUBLIC: PUBLIC_CORPUS} if profile == PUBLIC else HISTORICAL_CORPORA), **overrides}


def validate_corpora(corpora):
    from trace_report_public import validate_labels
    counts = {}
    for name, corpus in corpora.items():
        gold = load_gold(corpus)
        for filename, digest in gold["sha256"].items():
            source = fixture_path(corpus, gold, filename)
            if sha256(source.read_bytes()) != digest:
                raise ValueError(f"Frozen fixture failed its hash check: {source}")
        if name == PUBLIC:
            counts[name] = validate_labels(corpus, gold)
        else:
            counts[name] = {"documents": len(gold["sha256"]), "runs": len(gold["runs"])}
    return counts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("--output", type=Path, default=ROOT / "logs/retrieval-release-gate")
    common.add_argument("--profile", choices=(PUBLIC, "historical"))
    common.add_argument("--corpus", action="append", default=[], metavar="NAME=DIR")
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("validate-corpus", parents=[common])
    runner = commands.add_parser("run", parents=[common])
    runner.add_argument("--variant", choices=(*VARIANTS, ANCHORED_VARIANT), default="baseline")
    runner.add_argument("--revision", help="Build or commit identifier of the serving Roch instance")
    runner.add_argument("--api", required=True)
    runner.add_argument("--desktop-session", action="store_true",
                        help="Use the isolated backend's ROCH_DESKTOP_TOKEN for Roch API requests")
    runner.add_argument("--model-api", default="http://127.0.0.1:1234/v1")
    runner.add_argument("--model", default="google/gemma-4-e4b")
    runner.add_argument("--embedding", default="text-embedding-bge-m3")
    runner.add_argument("--repetitions", type=int, choices=(1, 2, 3), default=3)
    runner.add_argument("--timeout", type=int, default=1800)
    runner.add_argument("--cases", nargs="+")
    runner.add_argument("--retrieval-log", type=Path)
    runner.add_argument("--reuse-index", action="store_true", help="Read the archived originals and chunks without uploading")
    judge = commands.add_parser("summary", parents=[common])
    judge.add_argument("--variant", choices=(*VARIANTS, ANCHORED_VARIANT), default="baseline")
    judge.add_argument("--guardrail-proof", type=Path, help="Surefire XML with the required negative cases")
    judge.add_argument("--compatibility-proof", type=Path, help="Surefire XML for legacy read/re-export")
    revisions = commands.add_parser("compare-revisions", parents=[common])
    revisions.add_argument("--before-output", type=Path, required=True)
    revisions.add_argument("--before-variant", choices=(*VARIANTS, ANCHORED_VARIANT))
    revisions.add_argument("--after-variant", choices=(*VARIANTS, ANCHORED_VARIANT))
    revisions.add_argument("--latency-reference-output", type=Path,
                           help="Archived full-strategy output with the same expanded fixtures and models. "
                                "Required with --before-variant full-v2")
    revisions.add_argument("--guardrail-proof", type=Path)
    revisions.add_argument("--compatibility-proof", type=Path)
    args = parser.parse_args()
    corpora = parse_corpora(args.corpus, args.profile)
    public = PUBLIC in corpora
    if args.action == "validate-corpus":
        print(json.dumps(validate_corpora(corpora), ensure_ascii=False, indent=2))
        return 0
    if public:
        validate_corpora(corpora)
    if args.action == "compare-revisions":
        args.before_variant = args.before_variant or ("baseline" if public else "full")
        args.after_variant = args.after_variant or (args.before_variant if public else ANCHORED_VARIANT)
        if public and args.before_variant != args.after_variant:
            parser.error("Public revision pairs must use the same retrieval strategy")
        if public and args.latency_reference_output:
            parser.error("--latency-reference-output belongs to --profile historical")
        if not public and args.after_variant != ANCHORED_VARIANT:
            parser.error("The historical revision gate requires --after-variant full-v2")
        if args.before_variant == args.after_variant and args.before_output.resolve() == args.output.resolve():
            parser.error("Use distinct --before-output and --output directories for the two revisions")
    args.output.mkdir(parents=True, exist_ok=True)
    if args.action == "run":
        run(args, corpora)
        return 0
    if public:
        from trace_report_public import score_public
        return score_public(args, corpora)
    if args.action == "compare-revisions":
        from trace_report_release_score import summarize_revisions
        return summarize_revisions(args, corpora)
    from trace_report_release_score import summarize
    return summarize(args, corpora)


if __name__ == "__main__":
    raise SystemExit(main())
