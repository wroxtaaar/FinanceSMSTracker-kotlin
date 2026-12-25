"""Which Expense-app groups count toward Splitwise.

A group named "Personal" is left out by default: it is where personal spending is recorded in the Expense app without
being shared. The user can switch any group on or off in the Splitwise sheet. Each switch is stored as an override on
top of that default: `excluded` (switched off) and `included` (a Personal group the user switched back on). So a
group created later counts unless it is Personal, and a Personal group that is still empty stays left out.

The choice is read by the balances (the Splitwise sheet) and by the ledger: a row linked to a left-out group adds
nothing to the home Splitwise total.
"""
import json

PERSONAL = "personal"


def is_personal_name(name):
    return str(name or "").strip().lower() == PERSONAL


def _ids(raw):
    try:
        return {str(x) for x in json.loads(raw)} if raw else set()
    except (TypeError, ValueError):
        return set()


def overrides(conn):
    """(switched off, Personal groups switched back on) as saved."""
    row = conn.execute("SELECT excluded_json, included_json FROM expense_group_prefs WHERE id=1").fetchone()
    if not row:
        return set(), set()
    return _ids(row["excluded_json"]), _ids(row["included_json"])


def excluded_ids(conn, names, solo=None):
    """Ids of the groups left out. `names` maps a group id to its name (used for the default rule only).
    A group with only the user in it (a "Cash" group) owes nothing to anyone, so it is left out like Personal."""
    off, on = overrides(conn)
    by_default = {str(gid) for gid, name in names.items() if gid and is_personal_name(name)}
    if solo is None:
        solo = solo_from_cache(conn)
    return ((by_default | {str(x) for x in solo}) - on) | off


def names_from_cache(conn):
    """{group id: name} for every group in the saved balances."""
    row = conn.execute("SELECT payload FROM expense_balance_cache WHERE id=1").fetchone()
    if not row:
        return {}
    try:
        payload = json.loads(row["payload"])
    except (TypeError, ValueError):
        return {}
    return {g["id"]: g.get("name") or "" for p in payload.get("people", []) for g in p.get("groups", []) if g.get("id")}


def solo_from_cache(conn):
    """Ids of the groups with nobody but the user, as saved with the balances."""
    row = conn.execute("SELECT payload FROM expense_balance_cache WHERE id=1").fetchone()
    try:
        payload = json.loads(row["payload"]) if row else {}
    except (TypeError, ValueError):
        return set()
    return {str(g["id"]) for p in payload.get("people", []) for g in p.get("groups", []) if g.get("id") and g.get("solo")}


def excluded_for_ledger(conn):
    """The left-out groups as the ledger needs them, without any network call."""
    return excluded_ids(conn, names_from_cache(conn))


def set_counted(conn, group_id, counted, name=""):
    """Switch one group on (counted) or off. Returns nothing; read the result with excluded_ids."""
    gid = str(group_id)
    off, on = overrides(conn)
    if counted:
        off.discard(gid)
        if is_personal_name(name):
            on.add(gid)  # a Personal group the user wants counted
    else:
        off.add(gid)
        on.discard(gid)
    conn.execute(
        "INSERT OR REPLACE INTO expense_group_prefs(id, excluded_json, included_json) VALUES(1, ?, ?)",
        (json.dumps(sorted(off)), json.dumps(sorted(on))),
    )


def apply_to_payload(payload, excluded):
    """Mark every group row counted / not counted and recompute each person's totals. Pure on the payload."""
    for person in payload.get("people", []):
        rows = person.get("groups", [])
        for row in rows:
            row["counted"] = not row.get("id") or str(row["id"]) not in excluded
        person["totalMinor"] = sum(r["netMinor"] for r in rows if r["counted"])
        person["allMinor"] = sum(r["netMinor"] for r in rows)
    return payload
