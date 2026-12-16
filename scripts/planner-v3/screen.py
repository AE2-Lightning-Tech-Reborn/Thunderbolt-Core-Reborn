"""Summarize component successes on identical AWR requests without treating a miss as a proof."""
import argparse
import csv
from collections import Counter, defaultdict
from pathlib import Path


def screen(path):
    attempts = defaultdict(dict)
    with path.open(newline="") as source:
        for row in csv.DictReader(source):
            key, method = row["request"], row["method"]
            if method in attempts[key]:
                raise ValueError(f"duplicate attempt for {key}/{method}")
            attempts[key][method] = row
    if not attempts:
        raise ValueError("empty screen")
    methods = sorted(next(iter(attempts.values())))
    hits, unique, cheapest, stops = Counter(), Counter(), Counter(), Counter()
    solved = 0
    for key, runs in attempts.items():
        if sorted(runs) != methods:
            raise ValueError(f"incomplete screen for {key}")
        costs = {}
        for method, run in runs.items():
            if run["status"] == "pass":
                costs[method] = int(run["cost"])
                hits[method] += 1
            elif run["status"] == "cutoff":
                stops[method] += 1
            elif run["status"] != "none":
                raise ValueError(f"unexpected result for {key}/{method}")
        if costs:
            solved += 1
            if len(costs) == 1:
                unique[next(iter(costs))] += 1
            for method, cost in costs.items():
                if cost == min(costs.values()):
                    cheapest[method] += 1
    print(f"Union of executable plans: {solved}/{len(attempts)}")
    print("method,executable,unique,cheapest_including_ties,time_cutoffs")
    for method in methods:
        print(method, hits[method], unique[method], cheapest[method], stops[method], sep=",")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", type=Path)
    screen(parser.parse_args().csv)
