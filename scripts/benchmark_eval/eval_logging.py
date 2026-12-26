"""Shared CLI stderr logging configuration for ASTra benchmark evaluation scripts."""
import argparse
import logging
import sys

VALID_LOG_LEVELS = ("DEBUG", "INFO", "WARNING", "ERROR")
LOG_FORMAT = "%(asctime)s %(levelname)s [%(name)s] %(message)s"


def parse_log_level(value: str) -> str:
    """Validate and normalize a CLI --log-level argument."""
    normalized = str(value).strip().upper()
    if normalized not in VALID_LOG_LEVELS:
        raise argparse.ArgumentTypeError(
            f"Invalid --log-level '{value}'. Expected one of: {', '.join(VALID_LOG_LEVELS)}"
        )
    return normalized


def configure_cli_logging(level_name: str = "INFO") -> None:
    """Configure stdlib logging exclusively to stderr for CLI invocations."""
    normalized = parse_log_level(level_name)
    level = getattr(logging, normalized)
    root = logging.getLogger()
    root.setLevel(level)
    for existing in list(root.handlers):
        if getattr(existing, "_astra_eval_handler", False):
            root.removeHandler(existing)
    handler = logging.StreamHandler(sys.stderr)
    handler.setLevel(level)
    handler.setFormatter(logging.Formatter(LOG_FORMAT))
    handler._astra_eval_handler = True  # type: ignore[attr-defined]
    root.addHandler(handler)
