import os
from pathlib import Path

from flet_android_background import RetryWork, WorkItem


def save(item: WorkItem):
    target = Path(os.environ["FLET_APP_STORAGE_DATA"]) / f"{item.id}.txt"
    try:
        target.write_text(item.payload["text"], encoding="utf-8")
    except OSError as error:
        raise RetryWork() from error
