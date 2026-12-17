"""Verify camera CPU frames before, during, and after UI-driven pause."""
from pathlib import Path
import sys

MARKERS = ("quiet_start", "quiet_end", "resume_tap", "finished saved=false")
FRAME = "ShelfPulseNative: SHELFPULSE_LIVE_REPLAY signature="
UI = "ShelfPulseReplayQA: SHELFPULSE_LIVE_UI phase="

def validate(lines):
    stage = 0
    before = set()
    restarted = 0
    for line in lines:
        if UI in line:
            marker = line.split(UI, 1)[1].strip()
            if stage >= len(MARKERS) or marker != MARKERS[stage]:
                raise ValueError(f"Unexpected UI checkpoint: {marker}")
            stage += 1
        elif FRAME in line:
            signature = line.split(FRAME, 1)[1].strip()
            if signature not in {"cool backend=CPU", "warm backend=CPU"}:
                raise ValueError(f"Unexpected frame signature: {signature}")
            if stage == 0:
                before.add(signature)
            elif stage in (1, 2):
                raise ValueError("CPU frame reached inference while paused")
            elif stage == 3:
                restarted += 1
    if stage != len(MARKERS) or len(before) != 2 or restarted < 2:
        raise ValueError(f"Incomplete replay: UI checkpoints={stage}, colors={len(before)}, resumed frames={restarted}")
    return restarted

if __name__ == "__main__":
    try:
        resumed = validate(Path(sys.argv[1]).read_text().splitlines())
    except (OSError, ValueError) as exc:
        raise SystemExit(str(exc)) from exc
    print(f"Live replay verified: both colors before pause; no CPU frames during pause; {resumed} CPU frames after resume.")
