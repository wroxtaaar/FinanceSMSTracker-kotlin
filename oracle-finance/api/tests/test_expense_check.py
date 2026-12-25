"""Ledger <-> Expense app bridge (synthetic data only; no network)."""
import pytest
from app import db
from app import ledger as L
from app import expense_check as S
from tests.test_self_transfer import sms_debit
from app.db import connection

SINCE = S.track_from_ms("2026-11-25")
NOON = SINCE + 12 * 3_600_000
ME, DAD = "u-me", "u-dad"


def tx(id, ts, amount, merchant=None):
    return {"id": id, "timestamp": ts, "amount_minor": amount, "merchant_or_payee": merchant}


def test_one_row_becomes_one_expense_owed_in_full_by_the_other_person():
    rec = S.build_expense([tx("a", NOON, 28_500, "AABDA")], "20 ka adrak\n20 ke tamatar\n55 ki pyaz",
                          {"id": "g1", "members": [ME, DAD]}, ME, [], 111)
    assert rec["amount"] == 28_500 and rec["payer"] == ME and rec["createdBy"] == ME
    assert rec["splits"] == {DAD: 28_500}
    assert rec["description"] == "20 ka adrak\n20 ke tamatar\n55 ki pyaz"
    assert rec["notes"] == "20 ka adrak\n20 ke tamatar\n55 ki pyaz"
    assert rec["ledgerId"] == "a" and rec["ledgerIds"] == ["a"] and rec["groupId"] == "g1"
    assert rec["date"] == "2026-11-25"


def test_several_rows_are_one_expense_with_their_total_and_a_stable_id():
    rows = [tx("b", NOON + 5, 5_000, "STAR"), tx("a", NOON, 3_000, "AABDA")]
    one = S.build_expense(rows, "", None, ME, [{"id": ME, "isUser": True}, {"id": DAD, "isUser": True}], 1)
    two = S.build_expense(list(reversed(rows)), "", None, ME, [{"id": ME, "isUser": True}, {"id": DAD, "isUser": True}], 2)
    assert one["amount"] == 8_000 and one["ledgerIds"] == ["a", "b"]
    assert one["description"] == "AABDA, STAR"
    assert one["id"] == two["id"]  # re-adding the same rows updates the same expense


def test_a_long_description_is_shortened_but_kept_in_the_notes():
    text = "\n".join(f"{i}0 ki cheez {i}" for i in range(1, 40))
    rec = S.build_expense([tx("a", NOON, 100)], text, {"id": "g", "members": [ME, DAD]}, ME, [], 1)
    assert len(rec["description"]) <= S.DESCRIPTION_LIMIT and rec["description"].endswith("…")
    assert rec["notes"] == text


def test_split_errors_are_clear():
    for group, payer in (({"id": "g", "members": [DAD]}, ME),):
        try:
            S.build_expense([tx("a", NOON, 100)], "x", group, payer, [], 1)
        except S.ExpenseError as e:
            assert str(e)
        else:
            raise AssertionError("expected ExpenseError")


def test_three_people_share_equally_without_losing_a_paisa():
    rec = S.build_expense([tx("a", NOON, 100)], "x", {"id": "g", "members": [ME, "b", "c"]}, ME, [], 1)
    assert sorted(rec["splits"].values()) == [50, 50] and sum(rec["splits"].values()) == 100


def test_reconcile_lists_only_unlinked_unhandled_rows_since_the_start_date():
    rows = [
        {"id": "old", "timestamp": SINCE - 1000}, {"id": "linked", "timestamp": NOON},
        {"id": "skipped", "timestamp": NOON + 1}, {"id": "gone", "timestamp": NOON + 2},
    ]
    linked, handled, missing = S.reconcile(rows, {"linked"}, {"skipped"}, SINCE)
    assert (linked, handled, [m["id"] for m in missing]) == (1, 1, ["gone"])


def _configure(monkeypatch):
    for k, v in {"EXPENSE_SUPABASE_URL": "https://x.example", "EXPENSE_SUPABASE_KEY": "k",
                 "EXPENSE_EMAIL": "bot@example.com", "EXPENSE_PASSWORD": "pw"}.items():
        monkeypatch.setenv(k, v)


def test_add_then_check_end_to_end_with_a_fake_expense(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "expense.db"))
    db.init_db()
    _configure(monkeypatch)
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    L.set_manual_splitwise_total("INR", 0)
    for i, amount in enumerate((25_000, 31_000, 4_000)):
        L.sync_transaction(sms_debit(ts=NOON + i * 3_600_000, amount=amount, id=f"sms:{i}"))
    L.rebuild_manual_splitwise_total()

    store = {}
    monkeypatch.setattr(S, "_login", lambda s: {})
    monkeypatch.setattr(S, "_records", lambda s, h, coll: (
        [{"id": "g1", "name": "Ghar", "members": [ME, DAD]}] if coll == "groups"
        else [{"id": ME, "name": "Me", "isUser": True}, {"id": DAD, "name": "Dad", "isUser": True}] if coll == "people"
        else [{**r, "id": r["id"]} for r in store.values() if not r.get("deleted")]))
    monkeypatch.setattr(S, "_upsert", lambda s, h, rec, deleted=False, coll="expenses": store.__setitem__(rec["id"], {**rec, "deleted": deleted}))
    monkeypatch.setattr(S, "_landed", lambda s, coll, rid: rid in store and not store[rid].get("deleted"))

    assert [m["id"] for m in S.check()["missing"]] == ["sms:2", "sms:1", "sms:0"]
    S.add_expense(["sms:0", "sms:1"], "chai\nsamosa", "g1", ME)
    out = S.check()
    assert out["matched"] == 2 and [m["id"] for m in out["missing"]] == ["sms:2"]
    link = S.link_info("sms:1")
    assert link["linked"] and link["together"] == 2 and link["togetherMinor"] == 56_000
    (expense,) = store.values()
    assert expense["amount"] == 56_000 and expense["splits"] == {DAD: 56_000}

    S.mark_handled("sms:2")
    assert S.check()["missing"] == [] and S.check()["handled"] == 1

    # deleting the expense inside Expense makes its rows show up as missing again
    store[expense["id"]]["deleted"] = True
    assert [m["id"] for m in S.check()["missing"]] == ["sms:1", "sms:0"]

    # undo of one row of a combined expense only takes that row out; the others stay written to Expense
    S.add_expense(["sms:0", "sms:1"], "chai", "g1", ME)
    assert S.remove_expense("sms:0")["status"] == "removed"
    assert S.link_info("sms:0")["linked"] is False
    assert S.link_info("sms:1")["linked"] is True
    live = [r for r in store.values() if not r.get("deleted")]
    assert len(live) == 1 and live[0]["ledgerIds"] == ["sms:1"]
    # the last row leaving deletes the expense
    assert S.remove_expense("sms:1")["status"] == "removed"
    assert S.link_info("sms:1")["linked"] is False
    assert not [r for r in store.values() if not r.get("deleted")]


def test_credits_and_unknown_rows_cannot_be_added(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "expense2.db"))
    db.init_db()
    _configure(monkeypatch)
    try:
        S.add_expense(["nope"], "x", None, ME)
    except S.ExpenseError as e:
        assert "not found" in str(e)
    else:
        raise AssertionError("expected ExpenseError")


def test_check_is_quiet_when_not_configured_and_survives_a_expense_outage(monkeypatch):
    for k in ("EXPENSE_SUPABASE_URL", "EXPENSE_SUPABASE_KEY", "EXPENSE_EMAIL", "EXPENSE_PASSWORD"):
        monkeypatch.delenv(k, raising=False)
    assert S.check()["configured"] is False
    _configure(monkeypatch)
    monkeypatch.setattr(S, "fetch_expenses", lambda s=None: (_ for _ in ()).throw(S.ExpenseError("Expense HTTP 503")))
    out = S.check()
    assert out["configured"] and "503" in out["error"] and out["missing"] == []


def test_the_old_splits_env_names_still_work(monkeypatch):
    for k in ("SUPABASE_URL", "SUPABASE_KEY", "EMAIL", "PASSWORD"):
        monkeypatch.delenv(f"EXPENSE_{k}", raising=False)
        monkeypatch.setenv(f"SPLITS_{k}", "old")
    assert S.configured() is True
    monkeypatch.setenv("EXPENSE_EMAIL", "new")
    assert S.settings()["email"] == "new" and S.settings()["key"] == "old"


def test_old_splits_tables_are_carried_over(tmp_path, monkeypatch):
    from app.db import connection
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "legacy.db"))
    db.init_db()
    with connection() as conn:
        conn.execute("CREATE TABLE splits_links (transaction_id TEXT PRIMARY KEY, splits_id TEXT NOT NULL, description TEXT,"
                     " group_id TEXT, payer_id TEXT, amount_minor INTEGER NOT NULL, created_at INTEGER NOT NULL)")
        conn.execute("INSERT INTO splits_links VALUES('t1','led-1','chai','g','p',500,1)")
        conn.execute("CREATE TABLE splits_handled (transaction_id TEXT PRIMARY KEY, created_at INTEGER NOT NULL)")
        conn.execute("INSERT INTO splits_handled VALUES('t2',2)")
    db.init_db()
    with connection() as conn:
        assert conn.execute("SELECT expense_id FROM expense_links WHERE transaction_id='t1'").fetchone()[0] == "led-1"
        assert conn.execute("SELECT 1 FROM expense_handled WHERE transaction_id='t2'").fetchone() is not None
        names = {r["name"] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    assert "splits_links" not in names and "splits_handled" not in names


def test_one_transaction_can_be_split_into_parts_in_different_groups(tmp_path, monkeypatch):
    from app.ledger.splitwise import _ledger_splitwise_entries
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "split.db"))
    db.init_db()
    _configure(monkeypatch)
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    L.set_manual_splitwise_total("INR", 0)
    L.sync_transaction(sms_debit(ts=NOON, amount=30_000, id="sms:a"))
    L.rebuild_manual_splitwise_total()

    store = {}
    monkeypatch.setattr(S, "_login", lambda s: {})
    monkeypatch.setattr(S, "_records", lambda s, h, coll: (
        [{"id": "g1", "name": "Ghar", "members": [ME, DAD]}, {"id": "gp", "name": "Personal", "members": [ME]}] if coll == "groups"
        else [{"id": ME, "name": "Me", "isUser": True}, {"id": DAD, "name": "Dad", "isUser": True}] if coll == "people"
        else [{**r, "id": r["id"]} for r in store.values() if not r.get("deleted")]))
    monkeypatch.setattr(S, "_upsert", lambda s, h, rec, deleted=False, coll="expenses": store.__setitem__(rec["id"], {**rec, "deleted": deleted}))

    def counted():
        with db.connection() as conn:
            return {r["id"]: d for r, d in _ledger_splitwise_entries(conn, "INR")}.get("sms:a")

    # a first part only: the transaction still shows as missing, and counts in full
    out = S.split_expense("sms:a", [{"description": "for dad", "groupId": "g1", "payerId": ME, "amountMinor": 12_000}])
    assert out["allocatedMinor"] == 12_000 and out["remainingMinor"] == 18_000
    assert [m["id"] for m in S.check()["missing"]] == ["sms:a"]
    link = S.link_info("sms:a")
    assert link["split"] and link["linked"] is False and link["allocatedMinor"] == 12_000

    # the rest goes to Personal: fully allocated, and the Personal part leaves Splitwise
    S.split_expense("sms:a", [
        {"description": "for dad", "groupId": "g1", "payerId": ME, "amountMinor": 12_000},
        {"description": "mine", "groupId": "gp", "payerId": ME, "amountMinor": 18_000},
    ])
    assert S.check()["missing"] == [] and S.link_info("sms:a")["linked"] is True
    assert S.linked_ids(["sms:a"]) == ["sms:a"]
    live = [r for r in store.values() if not r.get("deleted")]
    assert sorted(r["amount"] for r in live) == [12_000, 18_000]
    assert all(r["ledgerIds"] == [] and r["partOf"] == "sms:a" for r in live)
    assert counted() == 12_000

    # a part removed inside Expense brings the dot back (the remote copy is the proof)
    S._refresh_remote_ledger_ids(S.settings())
    mine = next(r for r in live if r["amount"] == 18_000)
    store[mine["id"]]["deleted"] = True
    S._refresh_remote_ledger_ids(S.settings())
    assert [m["id"] for m in S.check()["missing"]] == ["sms:a"]

    # parts can never add up to more than the transaction
    try:
        S.split_expense("sms:a", [{"groupId": "g1", "payerId": ME, "amountMinor": 20_000},
                                  {"groupId": "g1", "payerId": ME, "amountMinor": 10_001}])
        assert False, "should have been refused"
    except S.ExpenseError as e:
        assert "more than" in str(e)

    # undo deletes every part
    S.split_expense("sms:a", [{"groupId": "g1", "payerId": ME, "amountMinor": 30_000}])
    assert S.remove_expense("sms:a")["status"] == "removed"
    assert [r for r in store.values() if not r.get("deleted")] == []
    assert S.link_info("sms:a")["linked"] is False


def test_borrowed_money_is_an_expense_the_other_person_paid_and_i_owe_in_full():
    rec = S.build_expense([tx("a", NOON, 6_000_000, "Papa")], "Salary", {"id": "g1", "members": [ME, DAD]}, DAD, [], 5)
    assert rec["payer"] == DAD and rec["splits"] == {ME: 6_000_000}


def test_changes_made_from_the_finance_app_show_up_in_the_expense_activity(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "activity.db"))
    db.init_db()
    _configure(monkeypatch)
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    L.set_manual_splitwise_total("INR", 0)
    L.sync_transaction(sms_debit(ts=NOON, amount=5_000, id="sms:a"))

    store = {}
    monkeypatch.setattr(S, "_login", lambda s: {})
    monkeypatch.setattr(S, "_records", lambda s, h, coll: (
        [{"id": "g1", "name": "Ghar", "members": [ME, DAD]}] if coll == "groups"
        else [{"id": ME, "name": "Me", "isUser": True}, {"id": DAD, "name": "Dad", "isUser": True}] if coll == "people"
        else []))
    monkeypatch.setattr(S, "_upsert", lambda s, h, rec, deleted=False, coll="expenses": store.__setitem__((coll, rec["id"]), rec))
    monkeypatch.setattr(S, "_fetch_record", lambda s, coll, rid: dict(store[(coll, rid)]) if (coll, rid) in store and not store[(coll, rid)].get("deleted") else None)

    S.add_expense(["sms:a"], "chai", "g1", ME)
    S.add_expense(["sms:a"], "chai and samosa", "g1", ME)  # an edit
    entries = [r for (c, _), r in store.items() if c == "activity"]
    assert [e["kind"] for e in entries] == ["edit"]
    assert entries[0]["note"] == [{"f": "description", "from": "chai", "to": "chai and samosa"}]
    assert entries[0]["items"][0]["coll"] == "expenses" and entries[0]["undone"] is False

    S.remove_expense("sms:a")
    kinds = sorted(r["kind"] for (c, _), r in store.items() if c == "activity")
    assert kinds == ["delete", "edit"]
    deleted = next(r for (c, _), r in store.items() if c == "activity" and r["kind"] == "delete")
    assert deleted["items"][0]["rec"]["description"] == "chai and samosa"


def _row(id, ts, amount, account_type, delta, description):
    return {"id": id, "timestamp": ts, "amountMinor": amount, "accountType": account_type,
            "deltaMinor": delta, "description": description}


def test_a_bank_debit_and_the_card_bill_payment_it_made_are_not_things_to_add_to_expense():
    rows = [
        _row("debit", NOON, 1_000_000, "BANK_ACCOUNT", 1_000_000, "One Mobikwik System"),
        _row("credit", NOON + 120_000, 1_000_000, "CREDIT_CARD", -1_000_000, "Credit Card Bill Payment"),
        _row("shop", NOON + 5, 50_000, "BANK_ACCOUNT", 50_000, "Shop"),
    ]
    assert S.own_card_payment_pairs(rows) == {"debit", "credit"}


def test_a_cred_payment_credit_filed_as_a_transfer_pairs_with_its_debit():
    credit = _row("credit", NOON + 1_000, 854_500, "CREDIT_CARD", -854_500, "CRED Club")
    credit["category"] = "TRANSFER"
    rows = [_row("debit", NOON, 854_500, "BANK_ACCOUNT", 854_500, "CRED Club"), credit]
    assert S.own_card_payment_pairs(rows) == {"debit", "credit"}


def test_a_card_payment_with_no_bank_debit_behind_it_still_needs_adding():
    rows = [_row("credit", NOON, 500_000, "CREDIT_CARD", -500_000, "Credit Card Bill Payment")]
    assert S.own_card_payment_pairs(rows) == set()


def test_equal_payments_pair_one_to_one_by_time():
    rows = [
        _row("d1", NOON, 1_000_000, "BANK_ACCOUNT", 1_000_000, "x"),
        _row("c1", NOON + 60_000, 1_000_000, "CREDIT_CARD", -1_000_000, "Credit Card Bill Payment"),
        _row("d2", NOON + 10 * 3_600_000, 1_000_000, "BANK_ACCOUNT", 1_000_000, "x"),
    ]
    # The second debit has no credit yet, so it is still one to add.
    assert S.own_card_payment_pairs(rows) == {"d1", "c1"}


def test_equal_payments_close_together_are_left_for_the_user_to_pair():
    rows = [
        _row("d1", NOON, 1_000_000, "BANK_ACCOUNT", 1_000_000, "x"),
        _row("d2", NOON + 60_000, 1_000_000, "BANK_ACCOUNT", 1_000_000, "x"),
        _row("c1", NOON + 90_000, 1_000_000, "CREDIT_CARD", -1_000_000, "Credit Card Bill Payment"),
    ]
    assert S.own_card_payment_pairs(rows) == set()  # either debit could be the one


def test_a_pair_made_by_hand_always_counts_and_frees_the_rest_for_the_automatic_match():
    rows = [
        _row("d1", NOON, 1_000_000, "BANK_ACCOUNT", 1_000_000, "x"),
        _row("d2", NOON + 60_000, 1_000_000, "BANK_ACCOUNT", 1_000_000, "x"),
        _row("c1", NOON + 90_000, 1_000_000, "CREDIT_CARD", -1_000_000, "Credit Card Bill Payment"),
        _row("c2", NOON + 7_200_000, 1_000_000, "CREDIT_CARD", -1_000_000, "Credit Card Bill Payment"),
    ]
    assert S.own_card_payment_pairs(rows, [("d1", "c1")]) == {"d1", "c1"}


def test_pairing_by_hand_is_stored_checked_and_undone():
    import pytest
    from app.ledger import sync_transaction
    from tests.test_self_transfer import Tx

    sync_transaction(Tx(id="sms:bank", amountMinor=500_000, type="DEBIT", bank="AXIS", accountLast4="3370",
                        reference=None, timestamp=NOON))
    sync_transaction(Tx(id="sms:other", amountMinor=400_000, type="CREDIT", bank="AXIS", accountLast4="1175",
                        reference=None, timestamp=NOON))
    # the card side must be on a card and equal in amount
    with pytest.raises(S.ExpenseError):
        S.pair_card_payment("sms:bank", "sms:other")
    with pytest.raises(S.ExpenseError):
        S.pair_card_payment("sms:bank", "nope")
    from app.db import connection
    with connection() as conn:
        conn.execute("UPDATE transactions SET account_type='CREDIT_CARD', amount_minor=500000 WHERE id='sms:other'")
    S.pair_card_payment("sms:bank", "sms:other")
    assert S.card_payment_pairs()["pairs"] == [{"debitId": "sms:bank", "creditId": "sms:other"}]
    S.unpair_card_payment("sms:other")
    assert S.card_payment_pairs()["pairs"] == []


def test_an_add_that_did_not_land_in_expense_is_an_error_and_links_nothing(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "expense.db"))
    db.init_db()
    _configure(monkeypatch)
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    L.set_manual_splitwise_total("INR", 0)
    L.sync_transaction(sms_debit(ts=NOON, amount=25_000, id="sms:0"))
    L.rebuild_manual_splitwise_total()
    monkeypatch.setattr(S, "_login", lambda s: {})
    monkeypatch.setattr(S, "_records", lambda s, h, coll: (
        [{"id": "g1", "name": "Ghar", "members": [ME, DAD]}] if coll == "groups"
        else [{"id": ME, "name": "Me", "isUser": True}, {"id": DAD, "name": "Dad", "isUser": True}] if coll == "people" else []))
    monkeypatch.setattr(S, "_upsert", lambda *a, **k: None)  # accepted, but nothing is kept
    monkeypatch.setattr(S, "_landed", lambda s, coll, rid: False)
    with pytest.raises(S.ExpenseError):
        S.add_expense(["sms:0"], "chai", "g1", ME)
    assert S.link_info("sms:0")["linked"] is False


def test_the_diagnostics_page_lists_the_newest_rows(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "diag.db"))
    db.init_db()
    _configure(monkeypatch)
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    L.sync_transaction(sms_debit(ts=NOON, amount=12_000, id="sms:diag"))
    from app.diagnostics import page
    html = page()
    assert "sms:diag" in html and "120.00" in html


def test_the_diagnostics_text_lists_rows(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "diag2.db"))
    db.init_db()
    _configure(monkeypatch)
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    L.sync_transaction(sms_debit(ts=NOON, amount=12_000, id="sms:diag2"))
    from app.diagnostics import text
    assert "sms:diag2" in text() and "120.00" in text()


def test_a_row_the_server_renamed_after_an_id_clash_is_found_by_the_phones_bare_id(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "clash.db"))
    db.init_db()
    _configure(monkeypatch)
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    old = sms_debit(ts=NOON - 40 * 86_400_000, amount=25_000, id="465")
    new = sms_debit(ts=NOON, amount=2_000_000, id="465")   # the phone reused id 465 for a new event
    L.sync_transaction(old)
    L.sync_transaction(new)
    info = S.link_info("465")
    assert info["transactionId"].startswith("465~")
    assert "465" in S.missing_ids()["ids"]


def test_old_missing_rows_are_skipped_once_and_today_keeps_its_dots(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "oneoff.db"))
    db.init_db()
    _configure(monkeypatch)
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    cutoff = S._ONE_TIME_SKIP_CUTOFF_MS
    L.sync_transaction(sms_debit(ts=cutoff - 3_600_000, amount=10_000, id="old1"))
    L.sync_transaction(sms_debit(ts=cutoff + 3_600_000, amount=20_000, id="today1"))
    assert {"old1", "today1"} <= set(S.missing_ids()["ids"])
    assert S.skip_missing_before_cutoff() == 1
    ids = S.missing_ids()["ids"]
    assert "old1" not in ids and "today1" in ids
    assert S.skip_missing_before_cutoff() == 0   # runs only once


def test_changing_a_credit_from_borrowed_to_payment_leaves_only_one_entry(tmp_path, monkeypatch):
    from tests.test_self_transfer import Tx
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "kind.db"))
    db.init_db()
    _configure(monkeypatch)
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    L.set_manual_splitwise_total("INR", 0)
    L.sync_transaction(Tx(id="sms:c", amountMinor=6_824_774, type="CREDIT", bank="AXIS", accountLast4="1111",
                          reference=None, timestamp=NOON))
    store = {}
    monkeypatch.setattr(S, "_login", lambda s: {})
    monkeypatch.setattr(S, "_records", lambda s, h, coll: (
        [{"id": "g1", "name": "Aaqib", "members": [ME, DAD]}] if coll == "groups"
        else [{"id": ME, "name": "Me", "isUser": True}, {"id": DAD, "name": "Dad", "isUser": True}] if coll == "people"
        else []))
    monkeypatch.setattr(S, "_upsert", lambda s, h, rec, deleted=False, coll="expenses": store.__setitem__((coll, rec["id"]), rec))
    monkeypatch.setattr(S, "_fetch_record", lambda s, coll, rid: dict(store[(coll, rid)]) if (coll, rid) in store and not store[(coll, rid)].get("deleted") else None)

    S.add_expense(["sms:c"], "Payment", "g1", DAD, borrowed=True)
    S.add_expense(["sms:c"], "Payment", "g1", DAD)  # now a payment
    live = sorted(c for (c, _), r in store.items() if c in ("expenses", "settlements") and not r.get("deleted"))
    assert live == ["settlements"]


def test_the_total_of_several_spends_is_split_over_groups_and_removing_one_frees_all(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "many.db"))
    db.init_db()
    _configure(monkeypatch)
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    L.set_manual_splitwise_total("INR", 0)
    L.sync_transaction(sms_debit(ts=NOON, amount=10_000, id="sms:a"))
    L.sync_transaction(sms_debit(ts=NOON + 60_000, amount=5_000, id="sms:b"))
    store = {}
    monkeypatch.setattr(S, "_login", lambda s: {})
    monkeypatch.setattr(S, "_records", lambda s, h, coll: (
        [{"id": "g1", "name": "Ghar", "members": [ME, DAD]}, {"id": "g2", "name": "Personal", "members": [ME]}] if coll == "groups"
        else [{"id": ME, "name": "Me", "isUser": True}, {"id": DAD, "name": "Dad", "isUser": True}] if coll == "people"
        else []))
    monkeypatch.setattr(S, "_upsert", lambda s, h, rec, deleted=False, coll="expenses": store.__setitem__((coll, rec["id"]), rec))
    monkeypatch.setattr(S, "_fetch_record", lambda s, coll, rid: dict(store[(coll, rid)]) if (coll, rid) in store and not store[(coll, rid)].get("deleted") else None)

    with pytest.raises(S.ExpenseError):  # must cover the whole total
        S.split_many_expense(["sms:a", "sms:b"], [{"groupId": "g1", "payerId": ME, "amountMinor": 12_000}])
    with pytest.raises(S.ExpenseError):
        S.split_many_expense(["sms:a"], [{"groupId": "g1", "payerId": ME, "amountMinor": 10_000}])

    out = S.split_many_expense(["sms:a", "sms:b"], [
        {"groupId": "g1", "payerId": ME, "amountMinor": 12_000, "description": "Saman"},
        {"groupId": "g2", "payerId": ME, "amountMinor": 3_000, "description": "Mine"}])
    assert out["transactions"] == 2
    live = [r for (c, _), r in store.items() if c == "expenses" and not r.get("deleted")]
    assert sorted(r["amount"] for r in live) == [3_000, 12_000]
    assert all(r["ledgerIds"] == [] for r in live)
    # a is fully covered by the first part (10,000); b is 2,000 from the first part and 3,000 from the second
    big = next(r for r in live if r["amount"] == 12_000)
    assert big["partShares"] == {"sms:a": 10_000, "sms:b": 2_000}
    assert S._part_totals_of(live) == {"sms:a": 10_000, "sms:b": 5_000}
    with connection() as conn:
        assert S._local_fully_split(conn) == {"sms:a", "sms:b"}

    S.remove_expense("sms:b")  # one row leaving frees the whole bundle
    assert [r for (c, _), r in store.items() if c == "expenses" and not r.get("deleted")] == []
    with connection() as conn:
        assert S._local_fully_split(conn) == set()


def test_flight_ticket_card_spends_go_to_the_friends_group_once(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "auto.db"))
    db.init_db()
    _configure(monkeypatch)
    monkeypatch.setenv("EXPENSE_AUTO_GROUP", "off")
    assert S.auto_rule() is None
    monkeypatch.delenv("EXPENSE_AUTO_GROUP")
    assert S.auto_rule()["group"] == "Aaqib"
    rows = [
        {"id": "a", "description": "MAKEMYTRIP INDIA PVT", "accountType": "CREDIT_CARD"},
        {"id": "b", "description": "Zomato", "accountType": "CREDIT_CARD"},
        {"id": "c", "description": "Cleartrip", "accountType": "BANK_ACCOUNT"},
    ]
    friend = "u-aaqib"
    monkeypatch.setattr(S, "_groups_people", lambda s, force=False, allow_stale=False: (
        [{"id": "g", "name": "aaqib", "members": [ME, friend]}],
        [{"id": ME, "isUser": True}, {"id": DAD, "isUser": True}, {"id": friend, "isUser": False}]))
    calls = []
    monkeypatch.setattr(S, "add_expense", lambda ids, desc, gid, payer, now_ms=None: calls.append((ids, desc, gid, payer)) or {"expenseId": "e1"})
    assert S.auto_add_tickets(rows) == ["a"]           # only the card spend at a travel merchant
    assert calls == [(["a"], "Ticket", "g", ME)]
    assert S.auto_add_tickets(rows) == []              # never twice, even if the entry is deleted later


def test_the_report_lists_auto_added_tickets_after_a_time(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "rep.db"))
    db.init_db()
    _configure(monkeypatch)
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    L.sync_transaction(sms_debit(ts=NOON, amount=500_000, id="sms:t"))
    with connection() as conn:
        conn.execute("INSERT INTO expense_links(transaction_id,expense_id,amount_minor,created_at) VALUES('sms:t','e1',500000,5)")
        conn.execute("INSERT INTO expense_auto_added(transaction_id,expense_id,created_at) VALUES('sms:t','e1',100)")
    monkeypatch.setattr(S, "missing_ids", lambda *a, **k: {})
    out = S.auto_added_report(50)
    assert out["group"] == "Aaqib" and [i["transactionId"] for i in out["items"]] == ["sms:t"]
    assert out["items"][0]["amountMinor"] == 500_000
    assert S.auto_added_report(100)["items"] == []


def test_a_group_with_only_the_user_counts_money_out_and_back_like_a_shared_debit():
    people = [{"id": "me", "name": "Me", "isUser": True}]
    groups = [{"id": "cash", "name": "Cash", "members": 1}]
    spent = {"id": "e1", "groupId": "cash", "payer": "me", "amount": 150_000, "splits": {"me": 150_000}}
    back = {"id": "s1", "groupId": "cash", "from": "me", "to": "me", "amount": 40_000}
    out = S.compute_balances(people, groups, [spent], [])
    assert out["people"][0]["groups"][0]["netMinor"] == 150_000 and out["people"][0]["totalMinor"] == 150_000
    out = S.compute_balances(people, groups, [spent], [back])
    assert out["people"][0]["totalMinor"] == 110_000
    group = {"id": "cash", "members": ["me"]}
    tx = [{"id": "t", "amount_minor": 40_000, "timestamp": 1_700_000_000_000, "merchant_or_payee": "ATM"}]
    rec = S.build_settlement(tx, "Cash put in", group, "me", people, 1)
    assert rec["from"] == "me" and rec["to"] == "me"
