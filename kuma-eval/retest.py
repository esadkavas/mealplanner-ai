"""Replay and obtain a fresh Judgment for one saved official KUMA Case."""

import json
import os
from pathlib import Path, PureWindowsPath

from kuma import create_run, to_json
from kuma.otlp import OtlpTraceReceiver

from evaluate import check_trace
from java_session import JavaSession


def main():
    filename = os.environ.get("KUMA_CASE_FILE", "")
    if (
        not filename.endswith("-case.json")
        or filename == "-case.json"
        or Path(filename).name != filename
        or PureWindowsPath(filename).name != filename
        or any(ord(char) < 32 for char in filename)
    ):
        raise ValueError("KUMA_CASE_FILE must be a plain file name ending in -case.json")

    results = Path("/results")
    with OtlpTraceReceiver() as receiver:
        run = create_run(
            repo_path="/workspace",
            storage_path=results,
            case_path=filename,
            track_files=True,
            upload_diff=False,
            save_local=True,
            trace_evidence=receiver.capture,
        )
        try:
            if run.case_origin != "official":
                raise ValueError("KUMA_CASE_FILE must contain an official Case")
            run.save_case(run.run_id + "-case.json")
            print(f"Reloaded Case: {run.case_id} from {filename}")
            group = run.executed_strategy_group
            if group:
                print("Group:", group["strategy_group_id"], group["strategy_group_version"])
            with JavaSession() as agent:
                while (case_input := run.get_input(full=True)) is not None:
                    with receiver.step() as settings:
                        output = agent.ask(case_input.payload, settings)
                    run.submit(output)
            report = to_json(run.report)
            path = results / (report["run_id"] + ".json")
            path.write_text(json.dumps(report, indent=2), encoding="utf-8")
            print("Report:", path.name)
            for item in run.history:
                check_trace(item)
            print("Run state:", run.state)
            print("Status:", report["status"])
            print("Issues:", len(report["issues"]))
            print("Evidence gaps:", len(report["evidence_gaps"]))
            print("Runtime warnings:", run.runtime_warnings)
        finally:
            if run.state in {"ready", "input_delivered"}:
                run.cancel()


if __name__ == "__main__":
    main()
