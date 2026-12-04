#!/usr/bin/env python3
"""Parse a ShostaEngine logcat capture into a per-turn CSV bench table.

Usage:
    adb logcat -s ShostaEngine > trail.txt
    python3 scripts/perf/parse-trail.py trail.txt [turns.csv]

Emits one row per conversation turn with the prompt-processing (prefill) and
generation (decode) measurements kept separate, which is the core requirement
of Performance Investigation 001 section C.
"""
import csv
import re
import sys

TURN_START = re.compile(
    r"turn start: history=(\d+) rendered_tokens=(\d+) new_tokens=(\d+) "
    r"reuse=(\d+) kv_pos=(\d+) ctx=(\d+)")
PREFILL_DONE = re.compile(
    r"prefill done: new=(\d+) tokens in (\d+) ms \(([\d.]+) tok/s\)")
TURN_FINISHED = re.compile(
    r"turn finished: (\d+) tokens in ([\d.]+)s \(([\d.]+) tok/s\) \| prompt: "
    r"new=(\d+) reuse=(\d+) prefill=(\d+)ms \(([\d.]+) tok/s\) rePrefill=(\d)")
MEMDUMP = re.compile(
    r"memdump\[(\w+)\]: rss=([\d.]+)MB anon=([\d.]+)MB file=([\d.]+)MB "
    r"peak=([\d.]+)MB vmsize=([\d.]+)MB model=([\d.]+)MB")
MODEL_LOADED = re.compile(r"model loaded in ([\d.]+)s")
DIVERGE = re.compile(r"KV state diverges from rendered history")
TRIM = re.compile(r"context window full - trimming")

FIELDS = ["turn", "history_msgs", "rendered_tokens", "new_tokens", "reused",
          "kv_pos", "ctx", "gen_tokens", "gen_seconds", "gen_tok_s",
          "prefill_ms", "prefill_tok_s", "full_reprefill", "events"]


def main() -> int:
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    src = sys.argv[1]
    dst = sys.argv[2] if len(sys.argv) > 2 else "turns.csv"

    turns, cur, events = [], None, []
    n = 0
    with open(src, errors="replace") as fh:
        for line in fh:
            m = TURN_START.search(line)
            if m:
                if cur:
                    turns.append(cur)
                n += 1
                cur = {"turn": n, "history_msgs": m[1], "rendered_tokens": m[2],
                       "new_tokens": m[3], "reused": m[4], "kv_pos": m[5],
                       "ctx": m[6], "gen_tokens": "", "gen_seconds": "",
                       "gen_tok_s": "", "prefill_ms": "", "prefill_tok_s": "",
                       "full_reprefill": "", "events": ""}
                continue
            m = PREFILL_DONE.search(line)
            if m and cur is not None:
                cur["prefill_ms"], cur["prefill_tok_s"] = m[2], m[3]
                continue
            m = TURN_FINISHED.search(line)
            if m and cur is not None:
                cur.update({"gen_tokens": m[1], "gen_seconds": m[2],
                            "gen_tok_s": m[3], "full_reprefill": m[8]})
                turns.append(cur)
                cur = None
                continue
            if cur is not None:
                if DIVERGE.search(line):
                    cur["events"] = (cur["events"] + ";diverge").strip(";")
                elif TRIM.search(line):
                    cur["events"] = (cur["events"] + ";trim").strip(";")
            m = MEMDUMP.search(line)
            if m:
                events.append("memdump:%s rss=%s anon=%s file=%s peak=%s"
                              % (m[1], m[2], m[3], m[4], m[5]))
                continue
            m = MODEL_LOADED.search(line)
            if m:
                events.append("load:%ss" % m[1])

    if cur:
        turns.append(cur)

    with open(dst, "w", newline="") as fh:
        w = csv.DictWriter(fh, fieldnames=FIELDS)
        w.writeheader()
        w.writerows(turns)

    print("wrote %d turns -> %s" % (len(turns), dst))
    if events:
        print("events: %s" % "; ".join(events))
    if turns:
        print()
        print("%-4s %-8s %-8s %-10s %-10s %-9s %s" %
              ("turn", "new_tok", "reuse", "prefill", "prefill_t/s", "gen_t/s", "flags"))
        for t in turns:
            print("%-4s %-8s %-8s %-10s %-10s %-9s %s" %
                  (t["turn"], t["new_tokens"], t["reused"],
                   t["prefill_ms"] + "ms" if t["prefill_ms"] else "-",
                   t["prefill_tok_s"] or "-", t["gen_tok_s"] or "-",
                   "RE-PREFILL" if t["full_reprefill"] == "1" else ""))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())