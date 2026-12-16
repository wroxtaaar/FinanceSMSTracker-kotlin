"""The Expense calls reuse one login and one copy of the groups/people (no network)."""
import time

import pytest

from app import expense_check as S


def _configure(monkeypatch):
    for k, v in {"EXPENSE_SUPABASE_URL": "https://x.example", "EXPENSE_SUPABASE_KEY": "k",
                 "EXPENSE_EMAIL": "bot@example.com", "EXPENSE_PASSWORD": "pw"}.items():
        monkeypatch.setenv(k, v)


class FakeNet:
    """Counts logins and record reads; can refuse the saved token once."""

    def __init__(self):
        self.logins = 0
        self.reads = []
        self.writes = []
        self.expenses = []  # what the fake Expense app holds: {"id", "data"}
        self.settlements = []
        self.groups = [{"id": "g1", "data": {"name": "Home", "members": ["a", "b"]}, "deleted": False}]
        self.refuse_next_read = False

    def http(self, method, url, headers, body=None):
        if "/auth/v1/token" in url:
            self.logins += 1
            return {"access_token": f"t{self.logins}", "expires_in": 3600}
        if method == "POST" and "/rest/v1/records" in url:
            self.writes.append(body)
            import json as _json
            for item in _json.loads(body):
                bucket = "settlements" if item["coll"] == "settlements" else "expenses"
                kept = [e for e in getattr(self, bucket) if e["id"] != item["id"]]
                if not item.get("deleted"):
                    kept.append({"id": item["id"], "data": item["data"]})
                setattr(self, bucket, kept)
            return None
        if "/rest/v1/records" in url:
            if self.refuse_next_read:
                self.refuse_next_read = False
                e = S.ExpenseError("Expense HTTP 401: expired")
                e.status = 401
                raise e
            coll = url.split("coll=eq.")[1].split("&")[0]
            self.reads.append(coll)
            if coll == "groups":
                return self.groups
            if coll == "people":
                return [{"id": "a", "data": {"name": "A", "isUser": True}, "deleted": False},
                        {"id": "b", "data": {"name": "B", "isUser": True}, "deleted": False}]
            if coll == "expenses":
                return [{"id": e["id"], "data": e["data"], "deleted": False} for e in self.expenses]
            if coll == "settlements":
                return [{"id": e["id"], "data": e["data"], "deleted": False} for e in self.settlements]
            return []
        raise AssertionError(url)


@pytest.fixture
def net(monkeypatch):
    _configure(monkeypatch)
    fake = FakeNet()
    monkeypatch.setattr(S, "_http", fake.http)
    return fake


def test_one_login_serves_many_calls(net):
    S.options()
    S.options()
    S.fetch_expenses()
    assert net.logins == 1


def test_options_are_served_from_the_copy_without_reading_again(net):
    first = S.options()
    again = S.options()
    assert first == again and first["groups"][0]["name"] == "Home"
    assert net.reads.count("groups") == 1 and net.reads.count("people") == 1


def test_a_stale_copy_is_returned_at_once_and_refreshed_behind(net, monkeypatch):
    S.options()
    monkeypatch.setattr(S, "GP_TTL_S", -1)  # everything is stale now
    started = []
    monkeypatch.setattr(S, "_refresh_groups_people_in_background", lambda s: started.append(1))
    assert S.options()["groups"][0]["id"] == "g1"
    assert started == [1]
    assert net.reads.count("groups") == 1  # no blocking read for the picker


def test_a_refused_token_is_renewed_once_and_the_call_succeeds(net):
    S.options()
    net.refuse_next_read = True
    out = S.fetch_expenses()  # uses the saved token, is refused, signs in again, retries
    assert out == [] and net.logins == 2


def test_the_login_is_renewed_before_it_runs_out(net, monkeypatch):
    S.options()
    monkeypatch.setitem(S._auth, "until", time.time() - 1)
    S.fetch_expenses()
    assert net.logins == 2


def test_other_errors_are_not_retried(net):
    S.options()
    original = net.http

    def boom(method, url, headers, body=None):
        if "/rest/v1/records" in url:
            raise S.ExpenseError("Expense HTTP 500: down")
        return original(method, url, headers, body)

    S._http = boom
    try:
        with pytest.raises(S.ExpenseError):
            S.fetch_expenses()
    finally:
        S._http = original
    assert net.logins == 1


def _ledger_with_one_debit(tmp_path, monkeypatch):
    from app import db
    from app import ledger as L
    from tests.test_self_transfer import sms_debit

    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "speed.db"))
    db.init_db()
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    L.set_manual_splitwise_total("INR", 0)
    L.sync_transaction(sms_debit(ts=S.track_from_ms("2026-11-25") + 12 * 3_600_000, amount=25_000, id="sms:one"))
    L.rebuild_manual_splitwise_total()


def test_an_add_with_everything_saved_is_one_write(net, tmp_path, monkeypatch):
    _ledger_with_one_debit(tmp_path, monkeypatch)
    S.options()  # the picker was opened first: login + groups + people saved
    logins, reads = net.logins, len(net.reads)
    out = S.add_expense(["sms:one"], "chai", "g1", "a")
    assert out["status"] == "ok"
    assert net.logins == logins and len(net.reads) == reads + 1  # only the read-back of the saved entry; nobody signed in again
    assert len(net.writes) == 1


def test_a_group_made_in_the_last_minute_is_found_by_one_fresh_read(net, tmp_path, monkeypatch):
    _ledger_with_one_debit(tmp_path, monkeypatch)
    S.options()
    net.groups.append({"id": "g2", "data": {"name": "New", "members": ["a", "b"]}, "deleted": False})
    out = S.add_expense(["sms:one"], "chai", "g2", "a")  # not in the saved copy yet
    assert out["status"] == "ok"
    assert net.reads.count("groups") == 2


def test_a_group_that_really_is_gone_is_refused_after_one_fresh_read(net, tmp_path, monkeypatch):
    _ledger_with_one_debit(tmp_path, monkeypatch)
    S.options()
    with pytest.raises(S.ExpenseError, match="no longer exists"):
        S.add_expense(["sms:one"], "chai", "nope", "a")
    assert net.reads.count("groups") == 2


def test_unreachable_and_server_errors_are_marked_transient_wrong_choices_are_not(monkeypatch):
    import urllib.error
    import urllib.request

    def unreachable(req, timeout=0):
        raise urllib.error.URLError("no route")

    monkeypatch.setattr(urllib.request, "urlopen", unreachable)
    with pytest.raises(S.ExpenseError) as e1:
        S._http("GET", "https://x.example", {})
    assert e1.value.transient is True and "unreachable" in str(e1.value)

    import io

    def http_error(code):
        def raiser(req, timeout=0):
            raise urllib.error.HTTPError("https://x.example", code, "m", {}, io.BytesIO(b"nope"))
        return raiser

    monkeypatch.setattr(urllib.request, "urlopen", http_error(503))
    with pytest.raises(S.ExpenseError) as e2:
        S._http("GET", "https://x.example", {})
    assert e2.value.transient is True and e2.value.status == 503

    monkeypatch.setattr(urllib.request, "urlopen", http_error(400))
    with pytest.raises(S.ExpenseError) as e3:
        S._http("GET", "https://x.example", {})
    assert e3.value.transient is False
    assert S.ExpenseError("That group no longer exists in Expense").transient is False


def test_linked_ids_say_which_transactions_are_already_in_expense(net, tmp_path, monkeypatch):
    _ledger_with_one_debit(tmp_path, monkeypatch)
    S.options()
    assert S.linked_ids(["sms:one", "sms:nope"]) == []
    S.add_expense(["sms:one"], "chai", "g1", "a")
    assert S.linked_ids(["sms:one", "sms:nope"]) == ["sms:one"]
    S.remove_expense("sms:one")
    assert S.linked_ids(["sms:one"]) == []


def _ledger_with_debits(tmp_path, monkeypatch):
    from app import db
    from app import ledger as L
    from tests.test_self_transfer import sms_debit

    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "missing.db"))
    db.init_db()
    since = S.track_from_ms("2026-11-25")
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 10_000_000)
    L.set_manual_splitwise_total("INR", 0)
    for rid, ts, amount in (("sms:old", since - 2 * 86_400_000, 11_000), ("sms:a", since + 12 * 3_600_000, 21_000),
                            ("sms:b", since + 13 * 3_600_000, 22_000), ("sms:c", since + 14 * 3_600_000, 23_000)):
        L.sync_transaction(sms_debit(ts=ts, amount=amount, id=rid))
    L.rebuild_manual_splitwise_total()


def test_missing_ids_cover_only_spends_since_the_start_date_not_added_and_not_skipped(net, tmp_path, monkeypatch):
    _ledger_with_debits(tmp_path, monkeypatch)
    S.options()
    first = S.missing_ids()
    assert first["configured"] and first["since"] == "2026-11-25"
    assert sorted(first["ids"]) == ["sms:a", "sms:b", "sms:c"]  # nothing before 25 Nov
    S.add_expense(["sms:a"], "chai", "g1", "a")
    assert sorted(S.missing_ids()["ids"]) == ["sms:b", "sms:c"]
    S.mark_handled("sms:b")
    assert S.missing_ids()["ids"] == ["sms:c"]
    S.mark_handled("sms:b", False)
    assert sorted(S.missing_ids()["ids"]) == ["sms:b", "sms:c"]


def test_an_entry_deleted_inside_the_expense_app_comes_back_as_missing(net, tmp_path, monkeypatch):
    _ledger_with_debits(tmp_path, monkeypatch)
    S.options()
    S.add_expense(["sms:a"], "chai", "g1", "a")
    S._refresh_remote_ledger_ids(S.settings())  # the copy of what the Expense app holds is now known
    assert "sms:a" not in S.missing_ids()["ids"]
    assert S.missing_ids()["checkedAgainstExpense"] is True

    net.expenses.clear()  # deleted in the Expense app itself
    S._refresh_remote_ledger_ids(S.settings())
    assert "sms:a" in S.missing_ids()["ids"]

    S.add_expense(["sms:a"], "chai again", "g1", "a")  # added again: never flickers back to missing
    assert "sms:a" not in S.missing_ids()["ids"]


def test_removing_from_expense_makes_the_transaction_missing_at_once(net, tmp_path, monkeypatch):
    _ledger_with_debits(tmp_path, monkeypatch)
    S.options()
    S.add_expense(["sms:a"], "chai", "g1", "a")
    S._refresh_remote_ledger_ids(S.settings())
    S.remove_expense("sms:a")
    assert "sms:a" in S.missing_ids()["ids"]


def test_a_duplicate_copy_of_a_missing_transaction_is_listed_too(net, tmp_path, monkeypatch):
    from app import ledger as L
    from app.db import connection
    from tests.test_self_transfer import sms_debit

    _ledger_with_debits(tmp_path, monkeypatch)
    L.sync_transaction(sms_debit(ts=S.track_from_ms("2026-11-25") + 15 * 3_600_000, amount=24_000, id="sms:copy"))
    with connection() as conn:
        conn.execute("UPDATE transactions SET duplicate_of='sms:c' WHERE id='sms:copy'")
    S.options()
    ids = S.missing_ids()["ids"]
    assert "sms:c" in ids and "sms:copy" in ids


def test_not_configured_means_no_dots(monkeypatch):
    for k in ("EXPENSE_SUPABASE_URL", "EXPENSE_SUPABASE_KEY", "EXPENSE_EMAIL", "EXPENSE_PASSWORD",
              "SPLITS_SUPABASE_URL", "SPLITS_SUPABASE_KEY", "SPLITS_EMAIL", "SPLITS_PASSWORD"):
        monkeypatch.delenv(k, raising=False)
    out = S.missing_ids()
    assert out["configured"] is False and out["ids"] == []


def _ledger_with_a_spend_and_a_credit(tmp_path, monkeypatch):
    from app import db
    from app import ledger as L
    from tests.test_self_transfer import sms_debit
    from tests.test_self_transfer import Tx

    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "credit.db"))
    db.init_db()
    since = S.track_from_ms("2026-11-25")
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 10_000_000)
    L.set_manual_splitwise_total("INR", 0)
    L.sync_transaction(sms_debit(ts=since + 12 * 3_600_000, amount=25_000, id="sms:spend"))
    L.sync_transaction(Tx(id="sms:in", amountMinor=40_000, type="CREDIT", bank="AXIS", accountLast4="1111",
                          reference=None, timestamp=since + 13 * 3_600_000))
    L.rebuild_manual_splitwise_total()


def test_money_received_is_saved_as_a_payment_not_an_expense(net, tmp_path, monkeypatch):
    _ledger_with_a_spend_and_a_credit(tmp_path, monkeypatch)
    S.options()
    info = S.link_info("sms:in")
    assert info["eligible"] and info["payment"]
    assert S.link_info("sms:spend")["payment"] is False
    out = S.add_expense(["sms:in"], "Card bill paid by B", "g1", "b")
    assert out["kind"] == "payment" and out["amountMinor"] == 40_000
    assert net.expenses == [] and len(net.settlements) == 1
    rec = net.settlements[0]["data"]
    assert rec["from"] == "b" and rec["to"] == "a" and rec["amount"] == 40_000
    assert rec["note"] == "Card bill paid by B" and rec["ledgerIds"] == ["sms:in"] and rec["groupId"] == "g1"
    assert S.linked_ids(["sms:in"]) == ["sms:in"]
    assert S.link_info("sms:in")["payment"] is True
    assert "sms:in" not in S.missing_ids()["ids"]  # added, so no dot


def test_removing_a_payment_deletes_it_from_settlements(net, tmp_path, monkeypatch):
    _ledger_with_a_spend_and_a_credit(tmp_path, monkeypatch)
    S.options()
    S.add_expense(["sms:in"], "bill", "g1", "b")
    assert S.remove_expense("sms:in")["status"] == "removed"
    assert net.settlements == [] and S.linked_ids(["sms:in"]) == []


def test_spends_and_credits_cannot_be_added_together(net, tmp_path, monkeypatch):
    _ledger_with_a_spend_and_a_credit(tmp_path, monkeypatch)
    S.options()
    with pytest.raises(S.ExpenseError, match="not both"):
        S.add_expense(["sms:spend", "sms:in"], "x", "g1", "a")


def test_a_row_already_in_a_left_out_group_can_still_be_updated(net, tmp_path, monkeypatch):
    from app.ledger import splitwise as SW

    _ledger_with_one_debit(tmp_path, monkeypatch)
    S.options()
    S.add_expense(["sms:one"], "chai", "g1", "a")
    monkeypatch.setattr(SW, "excluded_for_ledger", lambda conn: {"g1"})  # g1 is a group left out of Splitwise
    assert "sms:one" in S.eligible_rows()  # it used to drop out, so a retry was refused
    assert S.add_expense(["sms:one"], "chai tea", "g1", "a")["status"] == "ok"


def test_an_other_row_can_be_added_and_counts_in_a_normal_group(net, tmp_path, monkeypatch):
    from app import db
    from app.ledger.common import _resolve_transaction_row  # noqa: F401

    _ledger_with_one_debit(tmp_path, monkeypatch)
    with db.connection() as conn:
        conn.execute("UPDATE transactions SET category='OTHER' WHERE id='sms:one'")
    S.options()
    assert S.link_info("sms:one")["eligible"]
    assert "sms:one" in S.missing_ids()["ids"]  # every row gets the dot until it is added or skipped
    S.add_expense(["sms:one"], "chai", "g1", "a")
    assert "sms:one" in S.eligible_rows()  # now it counts toward Splitwise


def test_credits_get_a_dot_until_added_or_skipped(net, tmp_path, monkeypatch):
    _ledger_with_a_spend_and_a_credit(tmp_path, monkeypatch)
    S.options()
    assert {"sms:spend", "sms:in"} <= set(S.missing_ids()["ids"])
    S.mark_handled("sms:in")
    assert "sms:in" not in S.missing_ids()["ids"]


def test_a_group_with_only_the_payer_records_a_spend_for_yourself(net, tmp_path, monkeypatch):
    _ledger_with_one_debit(tmp_path, monkeypatch)
    net.groups.append({"id": "pg", "data": {"name": "Personal", "members": ["a"]}, "deleted": False})
    S.options()
    out = S.add_expense(["sms:one"], "chai", "pg", "a")
    assert out["status"] == "ok"
    rec = net.expenses[-1]["data"]
    assert rec["payer"] == "a" and rec["splits"] == {"a": rec["amount"]} and rec["groupId"] == "pg"
