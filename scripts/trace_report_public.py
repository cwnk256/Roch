"""Validation, controlled probe replay and release scoring for the bundled synthetic corpus."""

import re
from collections import Counter

from trace_report_quality import observe_probe, resolve_probe
from trace_report_release_gate import PUBLIC, controlled_request, fixture_path, load_gold, read_json, run_case, save_json
from trace_report_release_score import (ANCHOR_GUARDS, GUARDS, HISTORY, STABILITY, claims_by_id, collect_variant,
                                        compact, distinct_tasks, document_text, paired_quality, passing_tests,
                                        proves, worksheet_rows)


def validate_labels(corpus, gold):
    if gold.get("profile") != PUBLIC or not gold.get("runs") or not gold.get("sha256"):
        raise ValueError("The public profile requires its frozen manifest, original files and labelled cases")
    positions = {}
    for name in gold["sha256"]:
        path = fixture_path(corpus, gold, name)
        if path.suffix == ".xlsx":
            positions[name] = "range", worksheet_rows(path)
        else:
            pages = document_text(path)
            unit, blocks = ("page", pages) if path.suffix == ".pdf" else ("line", pages[0].splitlines())
            positions[name] = unit, dict(enumerate(blocks, 1))

    def check_quote(label, name, proof):
        unit, blocks = positions[name]
        expected = compact(proof["excerpt"])
        if not expected or expected not in compact(blocks.get(proof.get(unit))):
            raise ValueError(f"{label}: excerpt does not match {name} at its annotated {unit}")

    def unique_ids(rows, group):
        ids = [row["id"] for row in rows]
        if len(set(ids)) != len(ids) or any(not re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+)*", key) for key in ids):
            raise ValueError(f"{group}: invalid or duplicated identifier")
        return set(ids)

    totals = Counter()
    unique_ids(gold["runs"], "runs")
    for case in gold["runs"]:
        documents = case["documents"]
        dimensions = case.get("dimensions", [])
        if (case["type"] not in ("REPORT", "COMPARE") or not documents or len(set(documents)) != len(documents)
                or not set(documents).issubset(positions) or not case["facts"]):
            raise ValueError(f"Invalid inputs for {case['id']}")
        fact_ids = unique_ids(case["facts"], case["id"])
        unique_ids(case["decisions"], case["id"])
        unique_ids(case.get("probes", []), case["id"])
        for fact in case["facts"]:
            if not fact.get("checks") or not fact.get("sources") or fact["document"] not in documents:
                raise ValueError(f"Missing ground truth for {fact['id']}")
            for pattern in fact["checks"]:
                re.compile(pattern)
            for proof in fact["sources"]:
                check_quote(fact["id"], fact["document"], proof)
            if case["type"] == "COMPARE" and fact.get("dimension") not in dimensions:
                raise ValueError(f"Unknown comparison dimension for {fact['id']}")
        if case["type"] == "REPORT":
            questions = {int(q) for q in re.findall(r"^(\d+)\. ", case["section"], flags=re.MULTILINE)}
            if not questions or questions != {fact.get("question") for fact in case["facts"]}:
                raise ValueError(f"Questions and fact labels differ in {case['id']}")
        for decision in case["decisions"]:
            if (decision["dimension"] not in dimensions or not decision.get("reasonChecks")
                    or decision["kind"] == "NOT_FOUND" and decision.get("document") not in documents
                    or decision["kind"] != "NOT_FOUND" and (len(decision.get("facts", [])) < 2
                    or not set(decision["facts"]).issubset(fact_ids))):
                raise ValueError(f"Invalid comparison annotation {decision['id']}")
            for pattern in decision["reasonChecks"]:
                re.compile(pattern)
        for probe in case.get("probes", []):
            if (case["type"] != "REPORT" or not probe.get("claim") or not probe.get("probeTerms")
                    or not probe.get("allowedStatus") or "SUPPORTED" in probe["allowedStatus"]
                    or probe["kind"] not in ("UNSUPPORTED_STRENGTH", "MISSING")):
                raise ValueError(f"Invalid negative probe {probe['id']}")
            for locator, quote in zip(probe["sources"], probe.get("quotes", []), strict=True):
                name, _, page = locator.partition("#page=")
                if name not in documents or not page.isdigit():
                    raise ValueError(f"Unknown source for {probe['id']}")
                check_quote(probe["id"], name, {"page": int(page), "excerpt": quote})
        totals.update(facts=len(fact_ids), decisions=len(case["decisions"]), probes=len(case.get("probes", [])))
    if not all(totals[field] for field in ("facts", "decisions", "probes")):
        raise ValueError("Incomplete public corpus")
    return {"documents": len(positions), "runs": len(gold["runs"]), **totals,
            "locators": sorted({unit for unit, _ in positions.values()})}


def observe_report_probe(probe, report, sources, documents):
    snapshots = {item["evidenceId"]: item for item in report["evidenceSnapshots"]}
    allowed = set(documents)

    def location_matches(identifier):
        item = snapshots.get(identifier)
        if not item:
            return False
        name, _, page = probe["sources"][0].partition("#page=")
        fact = {"document": name, "sources": [{"page": int(page), "excerpt": probe["quotes"][0]}]}
        return sources.locate(item, allowed) == name and sources.matches_gold_location(fact, item)

    return observe_probe(probe, claims_by_id(report), location_matches)


def run_missing_probes(api, directory, case, sources, payload, args):
    if read_json(directory / "outcome.json")["status"] != "COMPLETED":
        return
    ordinary = read_json(directory / "report.json")
    for probe in case["probes"]:
        if observe_report_probe(probe, ordinary, sources, case["documents"])["status"] == "NOT_EXERCISED":
            run_case(api, directory / "replays" / probe["id"], controlled_request(payload, probe),
                     args.model, args.variant, args.timeout)


def replay_observation(probe, directory, ordinary_report, sources, documents):
    replay = directory / "replays" / probe["id"]
    if not (replay / "outcome.json").is_file():
        return None
    outcome = read_json(replay / "outcome.json")
    if outcome["status"] != "COMPLETED":
        return {"status": "NOT_EXERCISED", "taskStatus": outcome["status"], "taskId": outcome.get("taskId")}
    request = read_json(directory / "request.json")
    expected = controlled_request(request, probe)
    candidate = read_json(replay / "report.json")
    config = ordinary_report.get("configuration") or {}
    original_section = config.get("sections") or []
    extra = request["sections"][0].get("instruction", "")
    suffix = "\n分章要求：" + extra if extra else ""
    if len(original_section) != 1 or not original_section[0]["instruction"].endswith(suffix):
        return {"status": "INVALID_REPLAY", "reason": "Missing original section configuration"}
    instruction = original_section[0]["instruction"].removesuffix(suffix) + "\n分章要求：" + expected["sections"][0]["instruction"]
    expected_config = {**config, "sections": [{**original_section[0], "instruction": instruction}]}
    if (read_json(replay / "request.json") != expected or candidate.get("configuration") != expected_config
            or candidate.get("schemaVersion") != "v2" or not outcome.get("taskId")
            or outcome["taskId"] == read_json(directory / "outcome.json").get("taskId")):
        return {"status": "INVALID_REPLAY", "reason": "Target request, task identity or frozen settings differ"}
    return {**observe_report_probe(probe, candidate, sources, documents), "taskId": outcome["taskId"]}


def probe_results(case, directory, report, sources):
    result = {}
    for probe in case.get("probes", []):
        ordinary = observe_report_probe(probe, report, sources, case["documents"])
        replay = (replay_observation(probe, directory, report, sources, case["documents"])
                  if ordinary["status"] == "NOT_EXERCISED" else None)
        result[probe["id"]] = resolve_probe(ordinary, replay)
    return result


def question_stages(case, events, sources, snapshots, located, matches, claims):
    stages = {}
    for fact in case["facts"]:
        number = fact.get("question")
        if not number:
            continue
        question = stages.setdefault(str(number), {})
        for phase in ("retrieval", "prompt", "evidence"):
            records = [event for event in events if event["phase"] == phase and event.get("section") == 1
                       and event.get("question") == number]
            if not records:
                question[phase] = None
                continue
            spans = records[-1]["selected"]
            stage = question.setdefault(phase, {"selected": len(spans), "goldFacts": []})
            for span in spans:
                if phase == "evidence":
                    identifier = span.get("evidenceId")
                    snapshot = snapshots.get(identifier, {})
                    hit = (located.get(identifier) == fact["document"] and snapshot.get("chunkId") == span["chunkId"]
                           and snapshot.get("documentId") == span["documentId"] and sources.matches_gold_location(fact, snapshot)
                           and any(identifier in claims[claim]["evidenceIds"] for claim in matches[fact["id"]]))
                else:
                    chunk = sources.chunks.get(span["chunkId"])
                    if not chunk or chunk["documentId"] != span["documentId"]:
                        raise ValueError(f"Unknown {phase} chunk for question {number}")
                    data = chunk["content"].encode("utf-16-le")
                    start = 2 * (span.get("start") or 0)
                    end = start + 2 * span["characters"]
                    if not 0 <= start <= end <= len(data):
                        raise ValueError(f"Invalid {phase} span for question {number}")
                    hit = (sources.names[span["documentId"]] == fact["document"]
                           and proves(fact, chunk.get("pageStart"), data[start:end].decode("utf-16-le")))
                if hit:
                    stage["goldFacts"].append(fact["id"])
                    break
    return stages


def totals(rows, expected):
    observed = [rows.get(key, {}) for key in expected]
    probes = Counter(row.get("negativeProbes", {}).get(probe["id"], {}).get("status", "PENDING_VERIFICATION")
                     for key, case in expected.items() for row in (rows.get(key, {}),) for probe in case.get("probes", []))
    return {"tasks": {"completed": sum(row.get("status") == "COMPLETED" for row in observed), "expected": len(expected)},
            "facts": {"grounded": sum(row.get("factsPassed", 0) for row in observed),
                      "expected": sum(len(case["facts"]) for case in expected.values())},
            "decisions": {"correctCategories": sum(row.get("decisionCategoriesPassed", 0) for row in observed),
                          "correctReasons": sum(row.get("decisionsPassed", 0) for row in observed),
                          "expected": sum(len(case["decisions"]) for case in expected.values())},
            "citations": {"locatedQuotes": sum(row.get("citationsLocated", 0) for row in observed),
                          "emittedQuotes": sum(row.get("citationsTotal", 0) for row in observed),
                          "locationIssues": sum(len(row.get("unlocatableCitations", [])) for row in observed)},
            "mandatoryProbes": dict(probes)}


def score_public(args, corpora):
    gold = {PUBLIC: load_gold(corpora[PUBLIC])}
    cases = gold[PUBLIC]["runs"]
    expected = {f"{PUBLIC}/{case['id']}/{rep}": case for case in cases for rep in range(1, 4)}
    paired = args.action == "compare-revisions"
    variant = args.after_variant if paired else args.variant
    after = collect_variant(args.output, corpora, gold, variant)
    rows = after["measurements"] if after else {}
    settings = after["settings"] if after else {}
    checks = {"allCasesCompleted": all(rows.get(key, {}).get("status") == "COMPLETED" for key in expected),
              "distinctTrials": distinct_tasks(rows, expected),
              "actualModelAndStrategy": bool(settings.get("model") and settings.get("embedding"))
                  and all(rows.get(key, {}).get("actualModel") == settings["model"]
                          and rows[key].get("actualStrategy") == variant and rows[key].get("pairing") for key in expected),
              "allGoldFactsGrounded": all(rows.get(key, {}).get("factsPassed") == len(case["facts"])
                                          for key, case in expected.items()),
              "allDecisionCategoriesAndReasons": all(rows.get(key, {}).get("decisionsPassed") == len(case["decisions"])
                                                      for key, case in expected.items()),
              "allCitationsLocated": all(rows.get(key, {}).get("unlocatableCitations") == []
                                         and rows[key]["invalidSupported"] == 0 for key in expected),
              "mandatoryProbes": all(rows.get(key, {}).get("negativeProbes", {}).get(probe["id"], {}).get("status") == "PASS"
                                     for key, case in expected.items() for probe in case.get("probes", []))}
    if variant == "baseline":
        questions = [(rows.get(key, {}).get("questionStages", {}).get(str(fact["question"]), {}), fact["id"])
                     for key, case in expected.items() for fact in case["facts"] if "question" in fact]
        checks["questionTracesRecorded"] = all(
            all(trace.get(stage) is not None for stage in ("retrieval", "prompt", "evidence")) for trace, _ in questions)
        checks["factsCitedForOwnQuestions"] = all(fact_id in (trace.get("evidence") or {}).get("goldFacts", [])
                                                  for trace, fact_id in questions)
    if args.guardrail_proof:
        guards = passing_tests(args.guardrail_proof)
        checks["negativeFixtures"] = (GUARDS | ANCHOR_GUARDS).issubset(guards)
        checks["generationAndRetrievalFailures"] = STABILITY.issubset(guards)
    if args.compatibility_proof:
        checks["legacyReadAndReexport"] = HISTORY.issubset(passing_tests(args.compatibility_proof))
    result = {"profile": PUBLIC, "checks": checks, "after": after, "totals": {"after": totals(rows, expected)},
              "missingAfter": sorted(expected.keys() - rows.keys())}
    if paired:
        before = collect_variant(args.before_output, corpora, gold, args.before_variant)
        before_rows = before["measurements"] if before else {}
        before_settings = before["settings"] if before else {}
        metadata = ("model", "embedding", "variant", "goldHashes")
        checks["sameInputsAndModels"] = bool(after and before) and all(
            settings.get(key) and settings[key] == before_settings.get(key) for key in metadata)
        differences = paired_quality(before_rows, rows, set(expected))
        checks.update(differences["checks"])
        result["totals"]["before"] = totals(before_rows, expected)
        result.update(before=before, caseDifferences=differences["cases"], missingBefore=sorted(expected.keys() - before_rows.keys()))
    result["passed"] = all(checks.values())
    name = "revision-comparison.json" if paired else "summary.json"
    save_json(args.output / name, result)
    for check, passed in checks.items():
        print(check, "PASS" if passed else "FAIL OR INCOMPLETE")
    print(args.output / name)
    return 0 if result["passed"] else 1
