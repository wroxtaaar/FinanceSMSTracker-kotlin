import sys
from pathlib import Path

API_DIR = Path(__file__).resolve().parents[1]
if str(API_DIR) not in sys.path:
    sys.path.insert(0, str(API_DIR))
# ci trigger


import pytest


@pytest.fixture(autouse=True)
def _fresh_expense_caches():
    """The Expense login and groups/people copies are process-wide; every test starts without them."""
    from app import expense_check
    expense_check.clear_caches()
    yield
    expense_check.clear_caches()
