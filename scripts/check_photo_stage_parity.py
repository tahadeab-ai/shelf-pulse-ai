"""Compare CPU stage summaries without conflating parity with manual-count accuracy."""
import math
from pathlib import Path
import re
import sys

STAGES = ("PREPROCESS", "DECODE", "POST_NMS")
CASES = {
    "public-empty-shelf.png",
    "public-one-facing.png",
    "public-brie-facings.png",
    "public-office-negative.png",
    "public-water-oblique.png",
    "public-beans-dense.png",
    "public-nofrills-empty.png",
}
PATTERN = re.compile(r"\bSHELFPULSE_(PREPROCESS|DECODE|POST_NMS|PUBLIC_PHOTO|NATIVE_PARITY)\s+(.*)$")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def compare(lines):
    stages, ui, seen = {}, None, set()
    for line in lines:
        match = PATTERN.search(line)
        if not match:
            continue
        kind, body = match.groups()
        fields = dict(re.findall(r"(\w+)=([^\s]+)", body))
        if kind in STAGES:
            require(len(stages) < len(STAGES) and kind == STAGES[len(stages)],
                    f"unexpected stage {kind}: already captured {list(stages)}")
            stages[kind] = fields
        elif kind == "PUBLIC_PHOTO":
            require(ui is None and tuple(stages) == STAGES, f"{fields.get('fixture')}: incomplete app trace")
            ui, stages = (fields, stages), {}
        else:
            case = fields["fixture"]
            require(ui is not None and ui[0]["fixture"] == case and tuple(stages) == STAGES,
                    f"{case}: missing paired application and direct stage traces")
            require(case in CASES and case not in seen, f"{case}: unexpected or duplicate fixture")
            for stage in STAGES:
                app, direct = ui[1][stage].copy(), stages[stage].copy()
                if stage == "DECODE":
                    a, b = (float(x.pop("max_confidence")) for x in (app, direct))
                    require(math.isfinite(a) and math.isfinite(b) and abs(a - b) <= 0.01,
                            f"{case}: {stage} confidence differs: app={a}, direct={b}")
                require(app == direct, f"{case}: {stage} differs: app={app}, direct={direct}")
            require(stages["DECODE"]["after_geometry"] == stages["POST_NMS"]["candidates"] == fields["reported_raw"],
                    f"{case}: geometry output does not match NMS input")
            require(stages["POST_NMS"]["kept"] == fields["native_output"],
                    f"{case}: NMS output does not match native results")
            require(ui[0]["observed"] == fields["ui_observed"] == fields["default_visible"],
                    f"{case}: DISPLAY differs: app={ui[0]['observed']}, direct={fields['default_visible']}")
            require(fields["backend"] == "CPU", f"{case}: expected CPU")
            print(f"SHELFPULSE_STAGE_PARITY case={case} result=match "
                  f"after_geometry={fields['reported_raw']} post_nms={fields['native_output']} "
                  f"visible={fields['default_visible']} manual={ui[0]['expected']}")
            seen.add(case)
            stages, ui = {}, None
    require(seen == CASES and not stages and ui is None,
            f"incomplete parity log: missing={sorted(CASES - seen)}, pending={list(stages)}")


if __name__ == "__main__":
    try:
        with Path(sys.argv[1]).open(encoding="utf-8") as log:
            compare(log)
    except (KeyError, ValueError) as failure:
        raise SystemExit(f"ShelfPulse stage parity failed: {failure}") from failure
