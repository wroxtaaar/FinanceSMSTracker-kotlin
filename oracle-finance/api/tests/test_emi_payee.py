from app.ledger import emi

LOAN = {"emi_minor": 1110000, "bank": "Axis", "debit_last4": "3370", "start_day": 1, "due_day": 10}


def _row(payee):
    # 2026-09-10 09:05 IST
    return {"type": "DEBIT", "account_type": "BANK_ACCOUNT", "amount_minor": 1110000, "bank": "Axis",
            "account_last4": "3370", "merchant_or_payee": payee, "timestamp": 1789010112000}


def test_bank_narration_with_underscores_counts_as_the_emi():
    assert emi.is_emi_debit(LOAN, _row("PPR009312668590_EMI_10-09"))


def test_empty_or_null_payee_still_counts():
    assert emi.is_emi_debit(LOAN, _row(""))
    assert emi.is_emi_debit(LOAN, _row("null"))


def test_an_unrelated_payee_is_not_the_emi():
    assert not emi.is_emi_debit(LOAN, _row("Swiggy"))
    assert not emi.is_emi_debit(LOAN, _row("Premium Services"))
