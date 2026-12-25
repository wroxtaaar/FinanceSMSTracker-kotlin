"""Which Expense groups count toward Splitwise: the Personal group is left out by default and the user can choose."""
from app import db
from app import expense_check as S
from app import ledger as L
from app.expense_check import compute_balances
from app.ledger import expense_groups as G
from tests.test_self_transfer import sms_debit

W, P = "w", "p"
PEOPLE = [{"id": W, "name": "Wasiq", "isUser": True}, {"id": P, "name": "Papa", "isUser": True}]
GROUPS = [{"id": "home", "name": "Home"}, {"id": "pers", "name": "Personal"}]
EXPENSES = [
    {"groupId": "home", "payer": W, "amount": 10_000, "splits": {P: 10_000}},
    {"groupId": "pers", "payer": W, "amount": 4_000, "splits": {P: 4_000}},
]


def _fresh(tmp_path, monkeypatch, name):
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / name))
    db.init_db()


def _wasiq(payload):
    return next(p for p in payload["people"] if p["id"] == W)


def test_an_excluded_group_keeps_its_row_but_is_left_out_of_the_total():
    out = _wasiq(compute_balances(PEOPLE, GROUPS, EXPENSES, [], {"pers"}))
    assert {g["name"]: g["counted"] for g in out["groups"]} == {"Home": True, "Personal": False}
    assert out["totalMinor"] == 10_000 and out["allMinor"] == 14_000
    assert {g["name"]: g["netMinor"] for g in out["groups"]} == {"Home": 10_000, "Personal": 4_000}  # still visible


def test_without_an_exclusion_everything_counts_as_before():
    out = _wasiq(compute_balances(PEOPLE, GROUPS, EXPENSES, []))
    assert out["totalMinor"] == out["allMinor"] == 14_000
    assert all(g["counted"] for g in out["groups"])


def test_personal_is_left_out_by_default_and_each_switch_is_an_override(tmp_path, monkeypatch):
    _fresh(tmp_path, monkeypatch, "g1.db")
    names = {"home": "Home", "pers": " PERSONAL ", "trip": "Trip"}
    with db.connection() as conn:
        assert G.excluded_ids(conn, names) == {"pers"}  # the default rule, by name
        G.set_counted(conn, "home", False, "Home")
        assert G.excluded_ids(conn, names) == {"pers", "home"}  # Personal stays left out when another group is switched
        G.set_counted(conn, "pers", True, " PERSONAL ")
        assert G.excluded_ids(conn, names) == {"home"}  # Personal switched back on
        G.set_counted(conn, "home", True, "Home")
        assert G.excluded_ids(conn, names) == set()
        G.set_counted(conn, "pers", False, "Personal")
        assert G.excluded_ids(conn, names) == {"pers"}


def test_a_personal_group_that_is_still_empty_stays_left_out_after_another_switch(tmp_path, monkeypatch):
    _fresh(tmp_path, monkeypatch, "g1b.db")
    S._write_cache(compute_balances(PEOPLE, [GROUPS[0]], EXPENSES[:1], []))  # no Personal row yet: it has no expenses
    S.set_group_counted("home", False)
    S.apply_expense_to_cache({"id": "e1", "groupId": "pers", "payer": W, "amount": 900, "splits": {P: 900}}, "Personal", 1)
    out = _wasiq(S.cached_balances(max_age=10**12))
    assert {g["name"]: g["counted"] for g in out["groups"]} == {"Home": False, "Personal": False}
    assert out["totalMinor"] == 0 and out["allMinor"] == 10_900


def test_switching_a_group_recounts_the_saved_balances_at_once(tmp_path, monkeypatch):
    _fresh(tmp_path, monkeypatch, "g2.db")
    S._write_cache(compute_balances(PEOPLE, GROUPS, EXPENSES, [], {"pers"}), at=1_000)
    out = S.set_group_counted("home", False)
    assert _wasiq(out)["totalMinor"] == 0 and out["updatedAt"] == 1_000  # recounted, not read again from Expense
    out = S.set_group_counted("pers", True)
    assert _wasiq(out)["totalMinor"] == 4_000
    out = S.set_group_counted("home", True)
    assert _wasiq(out)["totalMinor"] == 14_000
    assert {g["name"]: g["counted"] for g in _wasiq(S.cached_balances(max_age=10**12))["groups"]} == {"Home": True, "Personal": True}


def test_a_copy_saved_before_this_feature_gets_its_flags_when_read(tmp_path, monkeypatch):
    _fresh(tmp_path, monkeypatch, "g3.db")
    old = compute_balances(PEOPLE, GROUPS, EXPENSES, [])
    for person in old["people"]:  # what the server saved before groups could be left out
        person.pop("allMinor"); [g.pop("counted") for g in person["groups"]]
    S._write_cache(old, at=1_000)
    out = S.cached_balances(max_age=10**12)
    assert _wasiq(out)["totalMinor"] == 10_000  # Personal is left out by name
    assert {g["name"]: g["counted"] for g in _wasiq(out)["groups"]} == {"Home": True, "Personal": False}


def test_a_new_expense_in_personal_does_not_move_the_total(tmp_path, monkeypatch):
    _fresh(tmp_path, monkeypatch, "g4.db")
    S._write_cache(compute_balances(PEOPLE, [GROUPS[0]], EXPENSES[:1], []))
    record = {"id": "e9", "groupId": "pers", "payer": W, "amount": 7_000, "splits": {P: 7_000}}
    S.apply_expense_to_cache(record, "Personal", 1)
    out = _wasiq(S.cached_balances(max_age=10**12))
    assert out["totalMinor"] == 10_000 and out["allMinor"] == 17_000
    assert {g["name"]: g["counted"] for g in out["groups"]}["Personal"] is False
    S.apply_expense_to_cache({"id": "e8", "groupId": "home", "payer": W, "amount": 500, "splits": {P: 500}}, "Home", 1)
    assert _wasiq(S.cached_balances(max_age=10**12))["totalMinor"] == 10_500


def test_a_row_recorded_under_personal_adds_nothing_to_the_home_splitwise_total(tmp_path, monkeypatch):
    _fresh(tmp_path, monkeypatch, "g5.db")
    L.set_balance("axis", "Axis", "INR", "BANK_ACCOUNT", "AXIS", "1111", 1_000_000)
    L.set_manual_splitwise_total("INR", 0)
    for i, amount in enumerate((25_000, 31_000)):
        L.sync_transaction(sms_debit(ts=1_800_000_000_000 + i * 3_600_000, amount=amount, id=f"sms:{i}"))
    L.rebuild_manual_splitwise_total()
    both = L.get_manual_splitwise_total("INR")
    assert both == 56_000

    S._write_cache(compute_balances(PEOPLE, GROUPS, EXPENSES, []))  # the saved balances know the group is called Personal
    with db.connection() as conn:
        conn.execute("INSERT INTO expense_links(transaction_id,expense_id,description,group_id,payer_id,amount_minor,created_at)"
                     " VALUES('sms:0','e1','chai','pers',?,25000,1)", (W,))
    assert L.get_manual_splitwise_total("INR") == 31_000  # sms:0 is in Personal: not counted

    S.set_group_counted("pers", True)  # the user switches Personal back on in the app
    assert L.get_manual_splitwise_total("INR") == 56_000
    S.set_group_counted("pers", False)
    assert L.get_manual_splitwise_total("INR") == 31_000


def test_a_group_with_only_the_user_is_left_out_like_personal(tmp_path, monkeypatch):
    import json
    from app import db
    from app.db import connection
    monkeypatch.setattr(db, "DB_PATH", str(tmp_path / "solo.db"))
    db.init_db()
    payload = {"people": [{"id": "me", "groups": [{"id": "cash", "name": "Cash", "netMinor": 0, "solo": True},
                                                  {"id": "home", "name": "Home", "netMinor": 5, "solo": False}]}]}
    with connection() as conn:
        conn.execute("INSERT OR REPLACE INTO expense_balance_cache(id,payload,updated_at) VALUES(1,?,0)", (json.dumps(payload),))
        assert G.excluded_for_ledger(conn) == {"cash"}
