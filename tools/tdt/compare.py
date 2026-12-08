#!/usr/bin/env python3
"""Compare recognition and forced alignment on the same annotated tracks."""
import argparse
import json
import math
import re
import statistics
import unicodedata
from pathlib import Path


def words(text):
    text = unicodedata.normalize("NFC", text).casefold().replace("ё", "е")
    return re.findall(r"[^\W_]+", text)


def edit_distance(reference, hypothesis):
    row = list(range(len(hypothesis) + 1))
    for index, expected in enumerate(reference, 1):
        next_row = [index]
        for offset, actual in enumerate(hypothesis, 1):
            next_row.append(min(row[offset] + 1, next_row[-1] + 1,
                                row[offset - 1] + (actual != expected)))
        row = next_row
    return row[-1]


def index_rows(rows):
    indexed = {row["id"]: row for row in rows}
    if not indexed or len(indexed) != len(rows):
        raise ValueError("Expected a non-empty corpus with unique track IDs")
    return indexed


def percentile_95(values):
    return sorted(values)[math.ceil(len(values) * 0.95) - 1]


def measure(corpus, results, mode):
    if corpus.keys() != results.keys():
        raise ValueError("Track IDs differ from the reference corpus")
    audio_ms = elapsed_ms = errors = word_count = 0
    boundary_errors = []
    failed_tracks = 0
    rejected_words = 0
    for track_id, reference in corpus.items():
        result = results[track_id]
        duration = reference["duration_ms"]
        elapsed = result["elapsed_ms"]
        if not math.isfinite(elapsed) or elapsed <= 0 or not math.isfinite(duration) or duration <= 0:
            raise ValueError(f"{track_id}: invalid audio or wall-clock duration")
        audio_ms += duration
        elapsed_ms += elapsed
        if mode == "recognition":
            expected = words(reference["text"])
            errors += edit_distance(expected, words(result["text"]))
            word_count += len(expected)
        else:
            expected = reference["words"]
            aligned = result["words"]
            word_count += len(expected)
            if aligned is None:
                failed_tracks += 1
                rejected_words += len(expected)
                continue
            if len(expected) != len(aligned):
                raise ValueError(f"{track_id}: alignment changed reference word count")
            previous_start = 0
            for reference_word, aligned_word in zip(expected, aligned):
                if words(reference_word["text"]) != words(aligned_word["text"]):
                    raise ValueError(f"{track_id}: alignment changed reference text")
                start, end = aligned_word["start_ms"], aligned_word["end_ms"]
                if not previous_start <= start <= end <= duration:
                    raise ValueError(f"{track_id}: invalid word boundaries")
                previous_start = start
                for boundary in ("start_ms", "end_ms"):
                    boundary_errors.append(abs(aligned_word[boundary] - reference_word[boundary]))

    if word_count == 0:
        raise ValueError("No reference words")
    metrics = {"tracks": len(corpus), "rtf": elapsed_ms / audio_ms}
    if mode == "recognition":
        metrics["wer"] = errors / word_count
    else:
        metrics.update(
            failed_tracks=failed_tracks,
            word_coverage=(word_count - rejected_words) / word_count,
            boundary_median_ms=statistics.median(boundary_errors) if boundary_errors else None,
            boundary_p95_ms=percentile_95(boundary_errors) if boundary_errors else None,
        )
    return metrics


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["recognition", "alignment"])
    parser.add_argument("corpus", type=Path, help="JSON array with id, duration_ms, text and optional words")
    parser.add_argument("runs", type=Path, nargs="+", help="JSON arrays with id, elapsed_ms and text or words")
    args = parser.parse_args()
    corpus = index_rows(json.loads(args.corpus.read_text(encoding="utf-8")))
    report = {}
    for run in args.runs:
        results = index_rows(json.loads(run.read_text(encoding="utf-8")))
        report[str(run)] = measure(corpus, results, args.mode)
    print(json.dumps(report, indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
