from datetime import datetime, timedelta, timezone

import pytest
from app import db
from app.ledger import emi

# A loan EMI is reserved from the 1st to the 10th of each month, so any test that reads "true available" would
# give a different answer depending on the day it runs. Tests that care about the EMI window set their own time.
_FIXED_NOW_MS = int(datetime(2026, 11, 15, 12, 0, tzinfo=timezone(timedelta(hours=5, minutes=30))).timestamp() * 1000)


@pytest.fixture(autouse=True)
def isolated_database(tmp_path, monkeypatch):
    path = str(tmp_path / "finance-test.db")
    monkeypatch.setattr(db, "DB_PATH", path)
    monkeypatch.setattr(emi, "now_ms", lambda: _FIXED_NOW_MS)
    db.init_db()
