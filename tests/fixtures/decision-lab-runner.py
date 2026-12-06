"""Deterministic stand-in for evaluation and fine-tuning on isolated runners."""

import argparse
import base64
import gzip
import hashlib
import json
import os
from pathlib import Path


def marker(name, payload):
    print(name, base64.b64encode(gzip.compress(json.dumps(payload).encode())).decode(), flush=True)


def main():
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--checkpoint", type=Path)
    mode.add_argument("--base-checkpoint", type=Path)
    parser.add_argument("--payload", required=True, type=Path)
    parser.add_argument("--slot", required=True)
    parser.add_argument("--out", type=Path)
    parser.add_argument("--baseline-checkpoint", type=Path)
    parser.add_argument("--baseline-slot")
    parser.add_argument("--fit-temperature", action="store_true")
    parser.add_argument("--epochs", type=int)
    parser.add_argument("--lr", type=float)
    parser.add_argument("--batch", type=int)
    parser.add_argument("--seed", type=int)
    args = parser.parse_args()

    assert args.payload == Path(os.environ["DEVMIND_LAB_PAYLOAD"])
    assert Path(__file__).resolve() == Path(os.environ["DEVMIND_LAB_SCRIPT"]).resolve()
    assert (args.checkpoint or args.base_checkpoint).is_dir()
    items = json.loads(args.payload.read_text(encoding="utf-8"))["items"]
    assert items and all(item["gold"] for item in items)
    report = {"schemaVersion": 1, "metrics": {"choice": {"accuracy": 0.75}},
              "baselines": {"random": 0.25, "majority": 0.5},
              "fixture": {"itemCount": len(items), "compared": args.baseline_checkpoint is not None}}
    if args.base_checkpoint:
        train = sum(item["split"] == "TRAIN" for item in items)
        val = sum(item["split"] == "VAL" for item in items)
        assert train and val and train + val == len(items)
        report["train"] = {"steps": args.epochs * train}
        weights = b"devmind isolated fixture weights"
        args.out.mkdir(parents=True, exist_ok=False)
        (args.out / "model.safetensors").write_bytes(weights)
        marker("DEVMIND_FINGERPRINT", {"path": args.out.as_posix(), "bytes": len(weights),
                                       "sha256": hashlib.sha256(weights).hexdigest()})
    elif args.baseline_checkpoint:
        assert args.baseline_checkpoint.is_dir()
        assert (args.checkpoint / "model.safetensors").is_file()
    print("e2e decision lab script completed", flush=True)
    marker("DEVMIND_REPORT", report)


if __name__ == "__main__":
    main()
