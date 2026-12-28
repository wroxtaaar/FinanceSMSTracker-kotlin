"""Bridge to the personal Expense app (Supabase): add a ledger expense to it, and list what is missing.

The server signs in with its own Supabase user (EXPENSE_EMAIL / EXPENSE_PASSWORD in the VPS .env,
never in the repo; that email must be in the Expense `allowed_users` table).

* add_expense: writes ONE Expense expense for ONE ledger row. The row id is stored in the expense as
  `ledgerId` and in the local `expense_links` table, so the link is exact and re-adding updates the same
  expense instead of creating a second one.
* check: ledger rows that raise Splitwise (delta > 0), dated on/after EXPENSE_TRACK_FROM, that are
  neither linked to a Expense expense nor marked handled. Nothing is guessed from amounts, because the
  expenses typed by hand in Expense are grouped differently from the bank rows.
"""
import hashlib
import json
import os
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone

from .db import connection
from .ledger import expense_groups as G
from .ledger.common import _resolve_transaction_row
from .ledger.splitwise import _ledger_splitwise_entries

IST = timezone(timedelta(hours=5, minutes=30))
DEFAULT_TRACK_FROM = "2026-11-25"
PAGE = 1000
DESCRIPTION_LIMIT = 200


class ExpenseError(RuntimeError):
    """A problem the user can act on (bad choice, Expense unreachable, ...)."""

    status = None  # the HTTP status when the problem came from the Expense app's server
    transient = False  # worth trying again later (Expense unreachable or having a bad moment), unlike a wrong choice


def _env(name, default=""):
    """EXPENSE_<name>, falling back to the old SPLITS_<name> so an existing .env keeps working."""
    return os.getenv(f"EXPENSE_{name}") or os.getenv(f"SPLITS_{name}") or default


def settings():
    return {
        "url": _env("SUPABASE_URL").strip().rstrip("/"),
        "key": _env("SUPABASE_KEY").strip(),
        "email": _env("EMAIL").strip(),
        "password": _env("PASSWORD"),
        "from": _env("TRACK_FROM").strip() or DEFAULT_TRACK_FROM,
    }


def configured(s=None):
    s = s or settings()
    return all(s[k] for k in ("url", "key", "email", "password"))


def track_from_ms(value):
    return int(datetime.strptime(value, "%Y-%m-%d").replace(tzinfo=IST).timestamp() * 1000)


def _http(method, url, headers, body=None):
    req = urllib.request.Request(url, data=body, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            raw = r.read().decode()
            return json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        error = ExpenseError(f"Expense HTTP {e.code}: {e.read().decode(errors='replace')[:160]}")
        error.status = e.code
        error.transient = e.code >= 500 or e.code == 429
        raise error from e
    except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
        error = ExpenseError(f"Expense unreachable: {getattr(e, 'reason', e)}")
        error.transient = True
        raise error from e


# ---- speed: one login, reused ------------------------------------------------------------------
# Signing in costs a round trip to the Expense app's database on every call. The access token lasts about an
# hour, so it is kept and only renewed shortly before it runs out (or when the server refuses it).
_auth = {"who": None, "headers": None, "until": 0.0}
_auth_lock = threading.Lock()


def _login(s, force=False):
    if not configured(s):
        raise ExpenseError("Expense is not configured on the server")
    who = (s["url"], s["email"], s["password"])
    with _auth_lock:
        if not force and _auth["who"] == who and time.time() < _auth["until"]:
            return _auth["headers"]
    login = _http(
        "POST", f"{s['url']}/auth/v1/token?grant_type=password",
        {"apikey": s["key"], "Content-Type": "application/json"},
        json.dumps({"email": s["email"], "password": s["password"]}).encode(),
    )
    headers = {"apikey": s["key"], "Authorization": f"Bearer {login['access_token']}",
               "Content-Type": "application/json"}
    lifetime = int(login.get("expires_in") or 3600) if isinstance(login, dict) else 3600
    user = (login.get("user") or {}).get("id") if isinstance(login, dict) else None
    with _auth_lock:
        _auth.update(who=who, headers=headers, until=time.time() + max(60, lifetime - 300), user=user)
    return headers


def _authed(s, fn):
    """fn(headers). If the saved token was refused (expired early or revoked), sign in again and retry once."""
    try:
        return fn(_login(s))
    except ExpenseError as e:
        if e.status in (401, 403):
            return fn(_login(s, force=True))
        raise


# Groups and people hardly ever change, so they are kept for a minute instead of being re-read for every
# screen opening and every Add. A stale copy is returned at once for the picker and refreshed in the background.
GP_TTL_S = 60
_gp = {"who": None, "at": 0.0, "groups": None, "people": None}
_gp_lock = threading.Lock()
_gp_refreshing = threading.Lock()


def clear_caches():
    """Forget the saved login and the groups/people copy (tests, and a way to force fresh reads)."""
    with _auth_lock:
        _auth.update(who=None, headers=None, until=0.0)
    with _gp_lock:
        _gp.update(who=None, at=0.0, groups=None, people=None)
    with _remote_lock:
        _remote.update(at=0.0, ids=None)


def _read_groups_people(s):
    return _authed(s, lambda h: (_records(s, h, "groups"), _records(s, h, "people")))


def _store_groups_people(s, groups, people):
    with _gp_lock:
        _gp.update(who=(s["url"], s["email"]), at=time.time(), groups=groups, people=people)


def _groups_people(s, force=False, allow_stale=False):
    """(groups, people) as raw Expense records, from the one-minute copy when it is fresh enough."""
    who = (s["url"], s["email"])
    with _gp_lock:
        have = _gp["groups"] is not None and _gp["who"] == who
        age = time.time() - _gp["at"]
        copy = (_gp["groups"], _gp["people"]) if have else None
    if not force and copy is not None:
        if age < GP_TTL_S:
            return copy
        if allow_stale:
            _refresh_groups_people_in_background(s)
            return copy
    groups, people = _read_groups_people(s)
    _store_groups_people(s, groups, people)
    return groups, people


def _refresh_groups_people_in_background(s):
    if not _gp_refreshing.acquire(blocking=False):
        return

    def run():
        try:
            _store_groups_people(s, *_read_groups_people(s))
        except Exception:  # the old copy stays; the next call tries again
            pass
        finally:
            _gp_refreshing.release()

    threading.Thread(target=run, daemon=True).start()


def warm():
    """Sign in and read groups/people once at start-up, so the first screen opening is already fast."""
    s = settings()
    if not configured(s):
        return
    try:
        _groups_people(s, force=True)
    except Exception:
        pass


def _records(s, headers, coll):
    out, offset = [], 0
    while True:
        query = urllib.parse.urlencode(
            {"select": "id,data,deleted", "coll": f"eq.{coll}", "order": "server_ts.asc",
             "limit": PAGE, "offset": offset})
        rows = _http("GET", f"{s['url']}/rest/v1/records?{query}", headers) or []
        for r in rows:
            data = r.get("data") or {}
            if r.get("deleted") or data.get("deleted"):
                continue
            out.append({**data, "id": r["id"]})
        if len(rows) < PAGE:
            return out
        offset += PAGE


def fetch_expenses(s=None):
    s = s or settings()
    return _authed(s, lambda h: _records(s, h, "expenses"))


def options(s=None):
    """Groups and people of the Expense app, for the pickers on the phone."""
    s = s or settings()
    raw_groups, raw_people = _groups_people(s, allow_stale=True)
    groups = [{"id": g["id"], "name": g.get("name") or "", "members": list(g.get("members") or [])}
              for g in raw_groups]
    people = [{"id": p["id"], "name": p.get("name") or "", "isUser": bool(p.get("isUser"))}
              for p in raw_people]
    return {"groups": groups, "people": people}


def compute_balances(people, groups, expenses, settlements, excluded=()):
    """What each of the Expense app's two accounts is owed (+) or owes (-), per group and overall.

    Same rule as the app's pairBalance: an expense paid by X adds each other person's share to what they
    owe X; a payment from A to B moves A's debt to B down. Expenses outside any group are "Non-group expenses".

    Groups in `excluded` (by default the one named Personal) keep their own row, marked `counted: false`, but are
    left out of `totalMinor`; `allMinor` is the sum of every group.
    """
    names = {g["id"]: g["name"] for g in groups}
    solo = {g["id"]: g.get("members", 2) <= 1 for g in groups}
    users = [p for p in people if p.get("isUser")] or list(people)

    def net(me, exps, sets, alone=False):
        """`alone`: a group with only the user in it (e.g. Cash). Money paid out of the bank counts in full, like
        a debit that others owe, and a payment back (cash put into the bank) takes it off again."""
        total = 0
        for e in exps:
            share = (e.get("splits") or {}).get(me, 0)
            if alone and e.get("payer") == me:
                total += int(e.get("amount") or 0)
            elif e.get("payer") == me:
                total += int(e.get("amount") or 0) - share
            else:
                total -= share
        for st in sets:
            amount = int(st.get("amount") or 0)
            if alone:
                total -= amount
            elif st.get("from") == me:
                total += amount
            elif st.get("to") == me:
                total -= amount
        return total

    out = []
    for user in users:
        rows = []
        for gid in [g["id"] for g in groups] + [None]:
            exps = [e for e in expenses if (e.get("groupId") or None) == gid]
            sets = [x for x in settlements if (x.get("groupId") or None) == gid]
            if not exps and not sets:
                continue
            rows.append({"id": gid, "name": names.get(gid) if gid else "Non-group expenses", "netMinor": net(user["id"], exps, sets, bool(gid) and solo.get(gid, False)),
                         "solo": bool(gid) and solo.get(gid, False)})
        out.append({"id": user["id"], "name": user.get("name") or "", "totalMinor": 0, "groups": rows})
    return G.apply_to_payload({"people": out}, {str(x) for x in excluded})


def balances(s=None):
    """Per-group balances straight from the Expense app (slow: reads every record). Use cached_balances."""
    s = s or settings()
    raw_groups, raw_people = _groups_people(s, force=True)  # a refresh must read the real thing
    groups = [{"id": g["id"], "name": g.get("name") or "", "members": len(g.get("members") or [])} for g in raw_groups]
    people = [{"id": p["id"], "name": p.get("name") or "", "isUser": bool(p.get("isUser"))} for p in raw_people]
    expenses, settlements = _authed(s, lambda h: (_records(s, h, "expenses"), _records(s, h, "settlements")))
    with connection() as conn:
        excluded = G.excluded_ids(conn, {g["id"]: g["name"] for g in groups})
    return compute_balances(people, groups, expenses, settlements, excluded)


# ---- local copy -------------------------------------------------------------------------------
# Reading the Expense app takes seconds, so the server keeps its own copy of the balances. Opening the
# Splitwise screen reads the copy; adding/removing an expense updates it at once; a background refresh
# from the Expense app keeps it honest (and picks up expenses typed in the Expense app itself).
CACHE_MAX_AGE_S = 120
_refresh_lock = threading.Lock()


def _read_cache():
    with connection() as conn:
        row = conn.execute("SELECT payload, updated_at FROM expense_balance_cache WHERE id=1").fetchone()
    if not row:
        return None
    return {**json.loads(row["payload"]), "updatedAt": row["updated_at"]}


def _write_cache(payload, at=None):
    """Save the copy. `at` keeps an earlier read time when the payload was only recounted, not read again."""
    payload = {k: v for k, v in payload.items() if k != "updatedAt"}
    now = int(at) if at else int(time.time())
    with connection() as conn:
        conn.execute("INSERT OR REPLACE INTO expense_balance_cache(id,payload,updated_at) VALUES(1,?,?)",
                     (json.dumps(payload), now))
    return {**payload, "updatedAt": now}


def refresh_balances():
    """Read the Expense app and replace the local copy."""
    return _write_cache(balances())


def _refresh_in_background():
    if not _refresh_lock.acquire(blocking=False):
        return

    def run():
        try:
            refresh_balances()
        except Exception:  # the old copy stays; the next call tries again
            pass
        finally:
            _refresh_lock.release()

    threading.Thread(target=run, daemon=True).start()


def cached_balances(max_age=CACHE_MAX_AGE_S):
    """The local copy, instantly. Stale copies are returned at once and refreshed behind the scenes."""
    cached = _read_cache()
    if cached is None:
        return refresh_balances()
    if any("counted" not in g for p in cached["people"] for g in p["groups"]):  # a copy saved before groups could be left out
        cached = _recount(cached)
    if time.time() - cached["updatedAt"] > max_age:
        _refresh_in_background()
    return cached


def _recount(payload):
    """Re-apply which groups count to the saved copy (no call to the Expense app) and save it."""
    names = {g["id"]: g.get("name") or "" for p in payload["people"] for g in p["groups"] if g.get("id")}
    with connection() as conn:
        excluded = G.excluded_ids(conn, names)
    return _write_cache(G.apply_to_payload(payload, excluded), at=payload.get("updatedAt"))


def set_group_counted(group_id, counted):
    """Switch one Expense group on or off for the Splitwise total (a tick box in the Splitwise sheet). Takes effect
    at once: the saved balances are recounted and, because the home Splitwise total is derived from the ledger,
    rows recorded under a switched-off group stop counting there too."""
    cached = _read_cache()
    names = {g["id"]: g.get("name") or "" for p in (cached or {}).get("people", []) for g in p["groups"] if g.get("id")}
    with connection() as conn:
        G.set_counted(conn, group_id, bool(counted), names.get(group_id, ""))
    return _recount(cached) if cached is not None else refresh_balances()


def apply_expense_to_cache(record, group_name, sign=1):
    """Add (sign=1) one expense to the local copy without waiting for the Expense app."""
    cached = _read_cache()
    if cached is None:
        return
    for person in cached["people"]:
        share = (record.get("splits") or {}).get(person["id"], 0)
        delta = (int(record["amount"]) - share) if record["payer"] == person["id"] else -share
        gid = record.get("groupId") or None
        row = next((g for g in person["groups"] if g["id"] == gid), None)
        alone = bool(gid) and (row.get("solo") if row else set((record.get("splits") or {})) <= {record["payer"]})
        if alone and record["payer"] == person["id"]:
            delta = int(record["amount"])
        if row is None:
            row = {"id": gid, "name": group_name if gid else "Non-group expenses", "netMinor": 0, "solo": alone}
            person["groups"].append(row)
        row["netMinor"] += sign * delta
        if gid and not row.get("name"):
            row["name"] = group_name
    names = {g["id"]: g.get("name") or "" for p in cached["people"] for g in p["groups"] if g.get("id")}
    with connection() as conn:
        excluded = G.excluded_ids(conn, names)
    _write_cache(G.apply_to_payload(cached, excluded))


def _day(ms):
    return datetime.fromtimestamp(ms / 1000, IST).date()


def _allocate(amount, n):
    base, extra = divmod(amount, n)
    return [base + (1 if i < extra else 0) for i in range(n)]


def build_expense(txs, description, group, payer_id, people, now_ms):
    """The Expense expense record (same shape the Expense app stores). Pure, for testing.

    `txs` are one or more ledger rows paid for together; the expense is their total.
    """
    txs = sorted(txs, key=lambda t: int(t["timestamp"]))
    amount = sum(int(t["amount_minor"]) for t in txs)
    if group:
        others = [m for m in group["members"] if m != payer_id]
        if payer_id not in group["members"]:
            raise ExpenseError("The payer is not a member of that group")
    else:
        others = [p["id"] for p in people if p["isUser"] and p["id"] != payer_id]
    # A group with only the payer in it (like Personal) is a spend for yourself: the payer owes their own share.
    solo = bool(group) and not others
    if not others and not solo:
        raise ExpenseError("There is nobody else to owe this amount")
    lines = [ln.strip() for ln in str(description or "").splitlines() if ln.strip()]
    if not lines:
        names = [str(t["merchant_or_payee"] or "").strip() for t in txs]
        lines = [", ".join(dict.fromkeys(n for n in names if n)) or "Expense"]
    title = "\n".join(lines)  # written on several lines stays on several lines
    if len(title) > DESCRIPTION_LIMIT:
        title = title[:DESCRIPTION_LIMIT - 1].rstrip() + "…"
    ids = [str(t["id"]) for t in txs]
    shares = {payer_id: amount} if solo else dict(zip(others, _allocate(amount, len(others))))
    return {
        "id": "led-" + hashlib.sha1("|".join(sorted(ids)).encode()).hexdigest()[:20],
        "createdBy": payer_id, "description": title, "amount": amount, "payer": payer_id,
        "groupId": group["id"] if group else None, "date": _day(int(txs[-1]["timestamp"])).isoformat(),
        "notes": "\n".join(lines) if len(lines) > 1 or title != lines[0] else "",
        "splitType": "equal", "splitValues": {}, "splits": shares,
        "ledgerId": ids[0], "ledgerIds": ids,
        "deleted": False, "createdAt": now_ms, "updatedAt": now_ms,
    }


def build_settlement(txs, description, group, payer_id, people, now_ms):
    """A payment record: `payer_id` paid the other user. Used when someone else pays a bill for me."""
    txs = sorted(txs, key=lambda t: int(t["timestamp"]))
    amount = sum(int(t["amount_minor"]) for t in txs)
    if group:
        if payer_id not in group["members"]:
            raise ExpenseError("The payer is not a member of that group")
        others = [m for m in group["members"] if m != payer_id]
        if not others and list(group["members"]) == [payer_id]:
            others = [payer_id]  # a group with only the user (Cash): money put back is a payment to oneself
        users = {p["id"] for p in people if p["isUser"]}
        others.sort(key=lambda m: m not in users)  # the money lands with one of the two logins first
    else:
        others = [p["id"] for p in people if p["isUser"] and p["id"] != payer_id]
    if not others:
        raise ExpenseError("There is nobody to record this payment to")
    note = ", ".join(ln.strip() for ln in str(description or "").splitlines() if ln.strip())
    if not note:
        names = [str(t["merchant_or_payee"] or "").strip() for t in txs]
        note = ", ".join(dict.fromkeys(n for n in names if n)) or "Payment"
    ids = [str(t["id"]) for t in txs]
    return {
        "id": "led-" + hashlib.sha1("|".join(sorted(ids)).encode()).hexdigest()[:20],
        "createdBy": others[0], "from": payer_id, "to": others[0], "amount": amount,
        "date": _day(int(txs[-1]["timestamp"])).isoformat(), "groupId": group["id"] if group else None,
        "note": note[:DESCRIPTION_LIMIT], "ledgerId": ids[0], "ledgerIds": ids,
        "deleted": False, "createdAt": now_ms, "updatedAt": now_ms,
    }


def _upsert(s, headers, record, deleted=False, coll="expenses"):
    body = [{"coll": coll, "id": record["id"], "data": record,
             "updated_at": record["updatedAt"], "deleted": deleted}]
    _http("POST", f"{s['url']}/rest/v1/records?on_conflict=coll,id",
          {**headers, "Prefer": "resolution=merge-duplicates,return=minimal"}, json.dumps(body).encode())


# ---- the Expense app's Activity tab: a change made from the finance app shows up there, with Undo -------------
_ACTIVITY_SKIP = {"id", "createdAt", "updatedAt", "deleted", "ledgerIds", "ledgerId", "partOf", "partIndex", "partShares"}
_ACTIVITY_SHOWN = ("description", "amount", "date", "payer")


def _fetch_record(s, coll, record_id):
    """The record as it is now in Expense (None if there is none or it cannot be read)."""
    try:
        query = urllib.parse.urlencode({"select": "data,deleted", "coll": f"eq.{coll}", "id": f"eq.{record_id}"})
        rows = _authed(s, lambda h: _http("GET", f"{s['url']}/rest/v1/records?{query}", h)) or []
        if rows and not rows[0].get("deleted") and not (rows[0].get("data") or {}).get("deleted"):
            return {**rows[0]["data"], "id": record_id}
    except Exception:
        pass
    return None


def _landed(s, coll, record_id):
    """Whether Expense really holds this record now (read back after a write)."""
    return _fetch_record(s, coll, record_id) is not None


def _log_activity(s, kind, coll, before, now_ms, after=None):
    """One Activity entry ("edited" / "deleted") in the format the Expense app writes itself. Never breaks the caller."""
    try:
        note = []
        if kind == "edit":
            norm = lambda v: "" if v in (None, "") else json.dumps(v, sort_keys=True)
            diff = [k for k in (set(before) | set(after)) - _ACTIVITY_SKIP if norm(before.get(k)) != norm(after.get(k))]
            if not diff:
                return
            note = [{"f": k, "from": before.get(k), "to": after.get(k)} for k in _ACTIVITY_SHOWN if k in diff]
            if len(note) != len(diff):
                note.append({"f": "other"})
        by = _auth.get("user") or before.get("createdBy") or before.get("payer") or ""
        entry = {"id": "act-" + hashlib.sha1(f"{coll}|{before.get('id')}|{kind}|{now_ms}".encode()).hexdigest()[:20],
                 "kind": kind, "by": by, "at": now_ms, "note": note, "undone": False, "deleted": False,
                 "createdAt": now_ms, "updatedAt": now_ms, "items": [{"coll": coll, "rec": before}]}
        _authed(s, lambda h: _upsert(s, h, entry, coll="activity"))
    except Exception:
        pass


def eligible_rows(currency="INR", honor_other=True):
    """Canonical ledger rows that raise Splitwise (a debit that is not an own-account transfer)."""
    with connection() as conn:
        out = {}
        for r, delta in _ledger_splitwise_entries(conn, currency, honor_left_out=False, honor_other=honor_other,
                                                  honor_salary=honor_other, honor_cashback=honor_other):
            if delta > 0:
                out[r["id"]] = {
                    "id": r["id"], "timestamp": int(r["timestamp"]), "amountMinor": int(r["amount_minor"]),
                    "deltaMinor": int(delta), "description": r["merchant_or_payee"],
                    "category": r["category"], "bank": r["bank"], "last4": r["account_last4"],
                    "accountType": r["account_type"],
                }
        return out


def payment_rows(currency="INR", honor_other=True):
    """Canonical ledger rows that lower Splitwise (money received, e.g. a card bill someone else paid).
    A salary credit is listed too, so it gets its amber dot: the person decides whether it goes to Expense."""
    with connection() as conn:
        out = {}
        for r, delta in _ledger_splitwise_entries(conn, currency, honor_left_out=False, honor_other=honor_other,
                                                  honor_salary=False, honor_cashback=honor_other):
            if delta < 0:
                out[r["id"]] = {
                    "id": r["id"], "timestamp": int(r["timestamp"]), "amountMinor": int(r["amount_minor"]),
                    "deltaMinor": int(delta), "description": r["merchant_or_payee"],
                    "category": r["category"], "bank": r["bank"], "last4": r["account_last4"],
                    "accountType": r["account_type"],
                }
        return out


def _canonical_row(transaction_id):
    with connection() as conn:
        row = _resolve_transaction_row(conn, transaction_id)
        return dict(row) if row else None


def _why_not_eligible(row):
    """One plain sentence for a row the phone is not asked to add to Expense (shown on the transaction screen)."""
    from .ledger import is_internal_transfer_transaction
    from .ledger.common import is_provisional_row
    category = str(row["category"] or "").strip().upper()
    if str(row["account_type"] or "").upper() not in ("BANK_ACCOUNT", "CREDIT_CARD"):
        return "Not a bank or card movement"
    if is_internal_transfer_transaction(row["id"]):
        return "Counted as a move between your own accounts"
    if is_provisional_row(row):
        return "Waiting for its account details"
    if category == "CASHBACK" and str(row["type"] or "").upper() == "CREDIT":
        return "Kept out of Expense because it is cashback"
    if category == "OTHER":
        return "Kept out of Expense because its category is Other"
    with connection() as conn:
        if conn.execute("SELECT 1 FROM card_payment_pairs WHERE debit_id=? OR credit_id=?", (row["id"], row["id"])).fetchone():
            return "Paired with a card bill payment"
    return "Not counted toward Splitwise"


def _why_no_dot(tid, row, currency):
    """For a row that can be added but is not on the amber-dot list: the reason the server leaves it off."""
    s = settings()
    with connection() as conn:
        if conn.execute("SELECT 1 FROM expense_links WHERE transaction_id=? LIMIT 1", (tid,)).fetchone():
            return None
        if conn.execute("SELECT 1 FROM expense_handled WHERE transaction_id=?", (tid,)).fetchone():
            return "Marked as skipped"
        if tid in _local_fully_split(conn):
            return "Already split into Expense"
    remote = _remote_ledger_ids(s)
    if remote is not None and tid in remote:
        return "The Expense app already holds an entry for this"
    rows = [r for r in {**eligible_rows(currency, honor_other=False), **payment_rows(currency, honor_other=False)}.values()]
    with connection() as conn:
        if tid in own_card_payment_pairs(rows, _manual_pairs(conn)):
            return "Counted as a card bill payment between your own accounts"
    return None


def link_info(transaction_id, currency="INR"):
    """Local state for one transaction: can it be added, is it already, was it skipped."""
    row = _canonical_row(transaction_id)
    out = {"configured": configured(), "eligible": False, "linked": False, "handled": False}
    if not row:
        out["note"] = "The server has no copy of this transaction (it was not sent from the phone yet)"
        return out
    tid = row["id"]
    out["transactionId"] = tid
    out["eligible"] = tid in eligible_rows(currency, honor_other=False)
    out["payment"] = False
    if not out["eligible"] and tid in payment_rows(currency, honor_other=False):
        out["eligible"] = out["payment"] = True
    if not out["eligible"]:
        out["note"] = _why_not_eligible(row)
    elif int(row["timestamp"]) < track_from_ms(settings()["from"]):
        out["note"] = "Older than the date Expense tracking starts from"
    if out["eligible"] and not out.get("note") and out["configured"]:
        out["note"] = _why_no_dot(tid, row, currency)
    if str(tid) != str(transaction_id) and not out.get("note"):  # the phone's row is filed as a copy of another one
        out["note"] = (f"Filed as a copy of {row['merchant_or_payee'] or 'another row'} "
                       f"{int(row['amount_minor']) / 100:,.2f} from {_day(int(row['timestamp'])).strftime('%d %b %Y')}"
                       f" (ref {row['reference'] or 'none'})")
    with connection() as conn:
        link = conn.execute("SELECT * FROM expense_links WHERE transaction_id=?", (tid,)).fetchone()
        out["handled"] = conn.execute(
            "SELECT 1 FROM expense_handled WHERE transaction_id=?", (tid,)).fetchone() is not None
    with connection() as conn:
        parts = [dict(p) for p in conn.execute(
            "SELECT expense_id, description, group_id, payer_id, amount_minor FROM expense_parts"
            " WHERE transaction_id=? ORDER BY position", (tid,))]
    if parts:
        allocated = sum(int(p["amount_minor"]) for p in parts)
        out.update(split=True, linked=allocated >= int(row["amount_minor"]), allocatedMinor=allocated,
                   amountMinor=int(row["amount_minor"]),
                   parts=[{"expenseId": p["expense_id"], "description": p["description"] or "", "groupId": p["group_id"],
                           "payerId": p["payer_id"], "amountMinor": int(p["amount_minor"])} for p in parts])
    if link:
        with connection() as conn:
            together = conn.execute(
                "SELECT COUNT(*) c, SUM(amount_minor) a FROM expense_links WHERE expense_id=?", (link["expense_id"],)).fetchone()
        out.update(linked=True, payment=link["kind"] in ("payment", "borrowed"), borrowed=link["kind"] == "borrowed", description=link["description"], groupId=link["group_id"], payerId=link["payer_id"],
                   together=int(together["c"]), togetherMinor=int(together["a"] or 0))
    return out


# ---- which transactions are still missing from Expense (the amber dot on the phone) -------------------------
# The server's own link table knows what was added from the finance app, but an entry deleted inside the Expense
# app would still look added. So a copy of the ledger ids that really exist in the Expense app is kept (at most two
# minutes old, refreshed in the background, never waited for) and trusted once it is there.
REMOTE_TTL_S = 120
_remote = {"at": 0.0, "ids": None}
_remote_lock = threading.Lock()
_remote_refreshing = threading.Lock()


def _ledger_ids_of(expenses):
    out = set()
    for e in expenses:
        out.update(e.get("ledgerIds") or ([e["ledgerId"]] if e.get("ledgerId") else []))
    return out


def _part_totals_of(expenses):
    """Per transaction: how much of it the live expenses written as its parts add up to."""
    totals = {}
    for e in expenses:
        if e.get("partShares"):  # a part of several transactions: how much of each one it covers
            for tid, share in e["partShares"].items():
                totals[str(tid)] = totals.get(str(tid), 0) + int(share or 0)
        elif e.get("partOf"):
            totals[str(e["partOf"])] = totals.get(str(e["partOf"]), 0) + int(e.get("amount") or 0)
    return totals


def _fully_split(conn, totals):
    """Of these {transaction: allocated}, the ones whose parts cover the whole transaction."""
    out = set()
    ids = list(totals)
    for start in range(0, len(ids), 500):
        chunk = ids[start:start + 500]
        for r in conn.execute("SELECT id, amount_minor FROM transactions WHERE id IN (%s)" % ",".join("?" * len(chunk)), chunk):
            if totals[r["id"]] >= int(r["amount_minor"]):
                out.add(r["id"])
    return out


def _local_fully_split(conn):
    return {r["transaction_id"] for r in conn.execute(
        "SELECT p.transaction_id FROM expense_parts p JOIN transactions t ON t.id=p.transaction_id"
        " GROUP BY p.transaction_id HAVING SUM(p.amount_minor) >= MAX(t.amount_minor)")}


def _refresh_remote_ledger_ids(s):
    expenses, settlements = _authed(s, lambda h: (_records(s, h, "expenses"), _records(s, h, "settlements")))
    ids = _ledger_ids_of(expenses) | _ledger_ids_of(settlements)
    totals = _part_totals_of(expenses)
    if totals:
        with connection() as conn:
            ids |= _fully_split(conn, totals)
    with _remote_lock:
        _remote.update(at=time.time(), ids=ids)
    return ids


def _refresh_remote_in_background(s):
    if not _remote_refreshing.acquire(blocking=False):
        return

    def run():
        try:
            _refresh_remote_ledger_ids(s)
        except Exception:  # the old copy stays; the next call tries again
            pass
        finally:
            _remote_refreshing.release()

    threading.Thread(target=run, daemon=True).start()


def _remote_ledger_ids(s):
    """Ledger ids of the expenses in the Expense app (a copy at most two minutes old), or None until first read."""
    with _remote_lock:
        ids, age = _remote["ids"], time.time() - _remote["at"]
    if ids is None or age > REMOTE_TTL_S:
        _refresh_remote_in_background(s)
    return ids


def _remember_remote(add=(), drop=()):
    """Keep the copy in step with what this server just did, so a fresh add never flickers back to 'missing'."""
    with _remote_lock:
        if _remote["ids"] is not None:
            _remote["ids"] = (_remote["ids"] | set(add)) - set(drop)


_CARD_PAYMENT_PAIR_MS = 30 * 60 * 1000


def _is_card_bill_credit(row):
    """A card credit that is a bill payment: named so, or filed as a transfer (CRED names the biller, not the bill)."""
    return ("bill payment" in str(row.get("description") or "").lower()
            or str(row.get("category") or "").upper() == "TRANSFER")


def own_card_payment_pairs(rows, manual=()):
    """Ids of bank debits and the card "bill payment" credits they paid.

    Paying your own card from your bank is money moving between your own accounts: the debit raises Splitwise,
    the card credit lowers it, and neither is something to put in Expense. A card credit with no such debit
    behind it (a bill someone else paid) is not paired, so it still shows as one to add.

    `manual` are pairs the user made: they always count, and their rows are never offered to the automatic match.
    The automatic match only pairs when it is unambiguous: equal payments close together could belong either way,
    and then the user pairs them by hand.
    """
    manual_ids = {i for pair in manual for i in pair}
    debits = [r for r in rows if r["accountType"] == "BANK_ACCOUNT" and r["deltaMinor"] > 0
              and r["id"] not in manual_ids]
    credits = [r for r in rows if r["accountType"] == "CREDIT_CARD" and r["deltaMinor"] < 0
               and _is_card_bill_credit(r) and r["id"] not in manual_ids]

    def near(debit, credit):
        return (credit["amountMinor"] == debit["amountMinor"]
                and abs(credit["timestamp"] - debit["timestamp"]) <= _CARD_PAYMENT_PAIR_MS)

    paired = set(manual_ids)
    for debit in debits:
        credit_options = [c for c in credits if near(debit, c)]
        if len(credit_options) != 1:
            continue
        credit = credit_options[0]
        if len([d for d in debits if near(d, credit)]) == 1:
            paired |= {debit["id"], credit["id"]}
    return paired


def _manual_pairs(conn):
    return [(r["debit_id"], r["credit_id"]) for r in conn.execute("SELECT debit_id, credit_id FROM card_payment_pairs")]


def card_payment_pairs():
    with connection() as conn:
        return {"pairs": [{"debitId": d, "creditId": c} for d, c in _manual_pairs(conn)]}


def pair_card_payment(debit_id, credit_id, now_ms=None):
    """The user says this bank debit and this card credit are one payment (the card bill paid from that account)."""
    debit, credit = _canonical_row(debit_id), _canonical_row(credit_id)
    if not debit or not credit:
        raise ExpenseError("Transaction not found")
    if debit["type"] != "DEBIT" or debit["account_type"] != "BANK_ACCOUNT":
        raise ExpenseError("Pick one bank debit")
    if credit["type"] != "CREDIT" or credit["account_type"] != "CREDIT_CARD":
        raise ExpenseError("Pick one credit on a card")
    if int(debit["amount_minor"]) != int(credit["amount_minor"]) or debit["currency"] != credit["currency"]:
        raise ExpenseError("The debit and the card credit must be the same amount")
    with connection() as conn:
        conn.execute("DELETE FROM card_payment_pairs WHERE debit_id=? OR credit_id=?", (debit["id"], credit["id"]))
        conn.execute("INSERT INTO card_payment_pairs(debit_id,credit_id,created_at) VALUES(?,?,?)",
                     (debit["id"], credit["id"], now_ms or int(datetime.now(timezone.utc).timestamp() * 1000)))
    return {"status": "ok", "debitId": debit["id"], "creditId": credit["id"]}


def unpair_card_payment(transaction_id):
    row = _canonical_row(transaction_id)
    tid = row["id"] if row else transaction_id
    with connection() as conn:
        conn.execute("DELETE FROM card_payment_pairs WHERE debit_id=? OR credit_id=?", (tid, tid))
    return {"status": "ok"}


def missing_ids(currency="INR"):
    """Transactions that should be in Expense but are not: spends and credits since the start date that are
    neither in the Expense app nor marked "skip". Includes the ids of their duplicate rows, so any copy of the
    transaction the phone holds is recognised."""
    s = settings()
    out = {"configured": configured(s), "since": s["from"], "ids": [], "checkedAgainstExpense": False}
    if not out["configured"]:
        return out
    since_ms = track_from_ms(s["from"])
    # Every spend and every credit counts here, including OTHER, salary and cashback: all of it normally goes to some group.
    rows = [r for r in {**eligible_rows(currency, honor_other=False), **payment_rows(currency, honor_other=False)}.values()
            if r["timestamp"] >= since_ms]
    with connection() as conn:
        local = {r["transaction_id"] for r in conn.execute("SELECT transaction_id FROM expense_links")}
        local |= _local_fully_split(conn)
        handled = {r["transaction_id"] for r in conn.execute("SELECT transaction_id FROM expense_handled")}
    remote = _remote_ledger_ids(s)
    linked = local if remote is None else remote
    with connection() as conn:
        own_payments = own_card_payment_pairs(rows, _manual_pairs(conn))
    missing_rows = [r for r in rows
                    if r["id"] not in handled and r["id"] not in linked and r["id"] not in own_payments]
    if remote is not None:
        added = set(auto_add_tickets(missing_rows))
        missing_rows = [r for r in missing_rows if r["id"] not in added]
    missing = [r["id"] for r in missing_rows]
    aliases = []
    with connection() as conn:
        for start in range(0, len(missing), 500):
            chunk = missing[start:start + 500]
            aliases += [r["id"] for r in conn.execute(
                "SELECT id FROM transactions WHERE duplicate_of IN (%s)" % ",".join("?" * len(chunk)), chunk)]
    # An id the server renamed after a clash ("887~1797...") is known to the phone by its bare id.
    aliases += [i.split("~", 1)[0] for i in missing if "~" in i and not str(i).startswith("gmail:")]
    out.update(ids=missing + aliases, checkedAgainstExpense=remote is not None)
    return out


DEFAULT_AUTO_KEYWORDS = "makemytrip,make my trip,cleartrip,akbar,goibibo,ixigo,easemytrip,yatra"


def auto_rule():
    """The "my friend's tickets" rule: card spends at these travel merchants go to one group, paid by me,
    owed in full by the other member. The group is "Aaqib" unless EXPENSE_AUTO_GROUP names another; "off" disables it."""
    group = _env("AUTO_GROUP").strip() or "Aaqib"
    if group.lower() == "off":
        return None
    words = [w.strip().lower() for w in (_env("AUTO_KEYWORDS") or DEFAULT_AUTO_KEYWORDS).split(",") if w.strip()]
    return {"group": group, "keywords": words, "description": _env("AUTO_DESCRIPTION").strip() or "Ticket"} \
        if group and words else None


def auto_matches(row, keywords):
    name = str(row.get("description") or row.get("merchant_or_payee") or "").lower()
    return str(row.get("accountType") or row.get("account_type") or "").upper() == "CREDIT_CARD" \
        and any(k in name for k in keywords)


def auto_add_tickets(missing_rows, now_ms=None):
    """Add the not-yet-added spends that match the rule to the friend's group. Each row is tried once only
    (remembered in expense_auto_added), so removing the entry later is respected. Returns the ids added."""
    rule = auto_rule()
    if not rule:
        return []
    s = settings()
    try:
        groups, people = _groups_people(s, allow_stale=True)
    except ExpenseError:
        return []
    group = next((g for g in groups if str(g.get("name") or "").strip().lower() == rule["group"].lower()), None)
    members = list((group or {}).get("members") or [])
    users = {p["id"] for p in people if p.get("isUser")}
    mine = [m for m in members if m in users]
    if not group or len(members) != 2 or len(mine) != 1:
        return []
    with connection() as conn:
        done = {r["transaction_id"] for r in conn.execute("SELECT transaction_id FROM expense_auto_added")}
    added = []
    for r in missing_rows:
        if r["id"] in done or not auto_matches(r, rule["keywords"]):
            continue
        now = now_ms or int(datetime.now(timezone.utc).timestamp() * 1000)
        with connection() as conn:  # remember first: a failure is retried never, not forever
            conn.execute("INSERT OR IGNORE INTO expense_auto_added(transaction_id,created_at) VALUES(?,?)", (r["id"], now))
        try:
            res = add_expense([r["id"]], rule["description"], group["id"], mine[0], now_ms=now)
        except ExpenseError:
            with connection() as conn:
                if not conn.execute("SELECT 1 FROM expense_links WHERE transaction_id=?", (r["id"],)).fetchone():
                    conn.execute("DELETE FROM expense_auto_added WHERE transaction_id=?", (r["id"],))
            continue
        with connection() as conn:
            conn.execute("UPDATE expense_auto_added SET expense_id=? WHERE transaction_id=?",
                         ((res or {}).get("expenseId") if isinstance(res, dict) else None, r["id"]))
        added.append(r["id"])
    return added


def auto_added_since(since_ms):
    """What the ticket rule added after `since_ms`, with what a notification needs to say."""
    with connection() as conn:
        rows = conn.execute(
            "SELECT a.transaction_id, a.expense_id, a.created_at, t.amount_minor, t.merchant_or_payee, t.account_last4, t.bank "
            "FROM expense_auto_added a JOIN expense_links l ON l.transaction_id=a.transaction_id "
            "LEFT JOIN transactions t ON t.id=a.transaction_id WHERE a.created_at>? ORDER BY a.created_at",
            (since_ms,)).fetchall()
    return [{"transactionId": r["transaction_id"], "expenseId": r["expense_id"], "createdAt": int(r["created_at"]),
             "amountMinor": int(r["amount_minor"] or 0), "merchant": r["merchant_or_payee"] or "",
             "last4": r["account_last4"] or "", "bank": r["bank"] or ""} for r in rows]


def auto_added_report(since_ms):
    """Runs the ticket rule on whatever is waiting, then lists what it added after `since_ms`."""
    missing_ids()
    rule = auto_rule()
    return {"group": rule["group"] if rule else "", "items": auto_added_since(int(since_ms or 0))}


def linked_ids(transaction_ids):
    """Which of these transactions are already in Expense. Answers with the ids it was asked about, after
    resolving duplicates (an id the phone knows may be a copy of another row)."""
    out = []
    with connection() as conn:
        for tid in transaction_ids:
            row = _resolve_transaction_row(conn, tid)
            if not row:
                continue
            if conn.execute("SELECT 1 FROM expense_links WHERE transaction_id=? LIMIT 1", (row["id"],)).fetchone():
                out.append(tid)
            elif row["id"] in _local_fully_split(conn):
                out.append(tid)
    return out


def _count_in_splitwise_if_group_counts(rows, group_id):
    """A row set to OTHER stays out of Splitwise in a left-out group (Personal); in any other group it counts."""
    others = [r["id"] for r in rows if str(r.get("category") or "").strip().upper() == "OTHER"]
    if not others:
        return
    with connection() as conn:
        if group_id and group_id in G.excluded_for_ledger(conn):
            return
        conn.executemany("UPDATE transactions SET category='Uncategorized' WHERE id=?", [(i,) for i in others])


def _why_not_counted(rows):
    """Say which rule keeps a row out of Splitwise, so the phone can show something useful."""
    with connection() as conn:
        counted = {r["id"]: d for r, d in _ledger_splitwise_entries(conn, "INR", honor_left_out=False)}
        for row in rows:
            rid = row["id"]
            if rid in counted and counted[rid]:
                continue
            what = str(row["merchant_or_payee"] or "This row")
            if rid not in counted:
                if row["currency"] != "INR":
                    return f"{what} is not in rupees"
                if row["duplicate_of"]:
                    return f"{what} is a duplicate of another row"
                if row["account_type"] not in ("BANK_ACCOUNT", "CREDIT_CARD"):
                    return f"{what} is not on a tracked bank account or card"
                return f"{what}: transfer, loan payment or unconfirmed"
            return f"{what}: category is {row['category'] or 'none'} on the server, so it is kept out of Splitwise"
    return "Only spends and money received that count toward Splitwise can be added"


def add_expense(transaction_ids, description, group_id, payer_id, now_ms=None, borrowed=False):
    """One Expense expense for one or more ledger rows (their sum). Re-adding the same rows updates it.

    `borrowed`: money received is not a settlement but a loan: an expense paid by `payer_id` that the other
    person owes in full ("you borrowed"). It lowers Splitwise the same way the credit already does."""
    if isinstance(transaction_ids, str):
        transaction_ids = [transaction_ids]
    s = settings()
    rows, seen = [], set()
    for tid in transaction_ids:
        row = _canonical_row(tid)
        if not row or row["status"] != "ACTIVE":
            raise ExpenseError("Transaction not found")
        if row["id"] not in seen:
            seen.add(row["id"])
            rows.append(row)
    if not rows:
        raise ExpenseError("Select at least one transaction")
    # A row marked OTHER (kept out of Splitwise) can still be added: choosing a group is the user's decision.
    eligible, payments = eligible_rows(honor_other=False), payment_rows(honor_other=False)
    if all(r["id"] in eligible for r in rows):
        kind = "expense"
    elif all(r["id"] in payments for r in rows):
        kind = "expense" if borrowed else "payment"
    elif any(r["id"] in eligible for r in rows) and any(r["id"] in payments for r in rows):
        raise ExpenseError("Select either spends or money received, not both")
    else:
        raise ExpenseError(_why_not_counted(rows))
    link_kind = "borrowed" if borrowed and kind == "expense" and all(r["id"] in payments for r in rows) else kind
    now_ms = now_ms or int(datetime.now(timezone.utc).timestamp() * 1000)
    for attempt in (0, 1):
        # The saved copy is at most a minute old; if the choice does not fit it, read fresh once before saying no.
        groups, people_raw = _groups_people(s, force=attempt == 1)
        group = next((g for g in groups if g["id"] == group_id), None) if group_id else None
        if group_id and group is None:
            if attempt == 0:
                continue
            raise ExpenseError("That group no longer exists in Expense")
        group = {"id": group["id"], "name": group.get("name") or "", "members": list(group.get("members") or [])} if group else None
        people = [{"id": p["id"], "isUser": bool(p.get("isUser"))} for p in people_raw]
        try:
            record = (build_settlement if kind == "payment" else build_expense)(
                rows, description, group, payer_id, people, now_ms)
        except ExpenseError:
            if attempt == 0:
                continue
            raise
        break
    _drop_parts(s, [r["id"] for r in rows], now_ms)  # a plain add replaces an earlier split of the same row
    with connection() as conn:  # rows leaving an older, different combination: drop that expense
        old_ids = {l["expense_id"] for l in conn.execute(
            "SELECT DISTINCT expense_id FROM expense_links WHERE transaction_id IN (%s)" % ",".join("?" * len(rows)),
            [r["id"] for r in rows])} - {record["id"]}
    with connection() as conn:
        replaced = conn.execute("SELECT 1 FROM expense_links WHERE expense_id=? LIMIT 1", (record["id"],)).fetchone()
    _count_in_splitwise_if_group_counts(rows, group_id)
    coll = "settlements" if kind == "payment" else "expenses"
    before = _fetch_record(s, coll, record["id"]) if replaced else None
    _authed(s, lambda h: _upsert(s, h, record, coll=coll))
    if not _landed(s, coll, record["id"]):  # never say "added" (or remember a link) for a write that did not land
        raise ExpenseError("Expense did not keep the entry. Nothing was linked; try again.")
    if before:
        _log_activity(s, "edit", coll, before, now_ms, after=record)
    if replaced:
        # A payment and an expense built from the same rows share one id, in two different collections. Changing
        # the kind (borrowed <-> payment) must remove the record left in the other one, or it shows twice.
        other = "expenses" if coll == "settlements" else "settlements"
        stale = _fetch_record(s, other, record["id"])
        if stale:
            _log_activity(s, "delete", other, stale, now_ms)
            _authed(s, lambda h: _upsert(
                s, h, {"id": record["id"], "deleted": True, "updatedAt": now_ms}, deleted=True, coll=other))
    if kind == "expense" and not old_ids and not replaced:  # a brand-new expense: show it in the local copy straight away
        apply_expense_to_cache(record, group["name"] if group else "", 1)
    else:
        _refresh_in_background()
    with connection() as conn:
        old_kind = {l["expense_id"]: l["kind"] for l in conn.execute(
            "SELECT expense_id, kind FROM expense_links WHERE expense_id IN (%s)" % ",".join("?" * max(len(old_ids), 1)),
            list(old_ids) or [""])}
    for old in old_ids:
        old_coll = "settlements" if old_kind.get(old) == "payment" else "expenses"
        gone_record = _fetch_record(s, old_coll, old)
        if gone_record:
            _log_activity(s, "delete", old_coll, gone_record, now_ms)
        _authed(s, lambda h, old=old, c=old_coll: _upsert(
            s, h, {"id": old, "deleted": True, "updatedAt": now_ms}, deleted=True, coll=c))
    with connection() as conn:
        released = []
        for old in old_ids:
            released += [x["transaction_id"] for x in conn.execute(
                "SELECT transaction_id FROM expense_links WHERE expense_id=?", (old,))]
            conn.execute("DELETE FROM expense_links WHERE expense_id=?", (old,))
        _remember_remote(add=[r["id"] for r in rows], drop=set(released) - {r["id"] for r in rows})
        for r in rows:
            conn.execute(
                "INSERT OR REPLACE INTO expense_links(transaction_id,expense_id,description,group_id,payer_id,amount_minor,created_at,kind)"
                " VALUES(?,?,?,?,?,?,?,?)",
                (r["id"], record["id"], str(description or ""), group_id, payer_id, int(r["amount_minor"]), now_ms, link_kind))
            conn.execute("DELETE FROM expense_handled WHERE transaction_id=?", (r["id"],))
    return {"status": "ok", "expenseId": record["id"], "kind": kind,
            "description": record.get("description") or record.get("note") or "",
            "count": len(rows), "amountMinor": record["amount"]}


def remove_expense(transaction_id, now_ms=None):
    """Undo: mark the Expense expense deleted (the Expense app syncs the deletion) and unlink all its rows."""
    s = settings()
    row = _canonical_row(transaction_id)
    if not row:
        raise ExpenseError("Transaction not found")
    now_ms = now_ms or int(datetime.now(timezone.utc).timestamp() * 1000)
    if _drop_parts(s, [row["id"]], now_ms):
        _remember_remote(drop=[row["id"]])
        _refresh_in_background()
        return {"status": "removed"}
    with connection() as conn:
        link = conn.execute("SELECT * FROM expense_links WHERE transaction_id=?", (row["id"],)).fetchone()
        others = [x["transaction_id"] for x in conn.execute(
            "SELECT transaction_id FROM expense_links WHERE expense_id=? AND transaction_id<>?",
            (link["expense_id"], row["id"]))] if link else []
    if not link:
        return {"status": "not_linked"}
    if others:
        # Added together with other rows: only this row leaves. The expense is rewritten for the rest, never deleted.
        add_expense(others, link["description"], link["group_id"], link["payer_id"], now_ms,
                    borrowed=link["kind"] == "borrowed")
        with connection() as conn:
            conn.execute("DELETE FROM expense_links WHERE transaction_id=?", (row["id"],))
        _remember_remote(drop=[row["id"]])
        return {"status": "removed"}
    coll = "settlements" if link["kind"] == "payment" else "expenses"
    gone_record = _fetch_record(s, coll, link["expense_id"])
    if gone_record:
        _log_activity(s, "delete", coll, gone_record, now_ms)
    _authed(s, lambda h: _upsert(s, h, {"id": link["expense_id"], "deleted": True, "updatedAt": now_ms},
                                 deleted=True, coll=coll))
    with connection() as conn:
        gone = [x["transaction_id"] for x in conn.execute(
            "SELECT transaction_id FROM expense_links WHERE expense_id=?", (link["expense_id"],))]
        conn.execute("DELETE FROM expense_links WHERE expense_id=?", (link["expense_id"],))
    _remember_remote(drop=gone)
    _refresh_in_background()
    return {"status": "removed"}


def _drop_parts(s, transaction_ids, now_ms):
    """Delete the Expense entries written as parts of these transactions and forget the parts. True if there were any.

    A part written for several transactions at once belongs to all of them: dropping it frees every one of them."""
    with connection() as conn:
        found = [dict(r) for r in conn.execute(
            "SELECT transaction_id, expense_id FROM expense_parts WHERE transaction_id IN (%s)"
            % ",".join("?" * len(transaction_ids)), list(transaction_ids))]
        expense_ids = sorted({p["expense_id"] for p in found})
        affected = {r["transaction_id"] for r in conn.execute(
            "SELECT transaction_id FROM expense_parts WHERE expense_id IN (%s)" % ",".join("?" * len(expense_ids)),
            expense_ids)} if expense_ids else set()
    for expense_id in expense_ids:
        gone_record = _fetch_record(s, "expenses", expense_id)
        if gone_record:
            _log_activity(s, "delete", "expenses", gone_record, now_ms)
        _authed(s, lambda h, expense_id=expense_id: _upsert(
            s, h, {"id": expense_id, "deleted": True, "updatedAt": now_ms}, deleted=True))
    if found:
        with connection() as conn:
            conn.execute("DELETE FROM expense_parts WHERE expense_id IN (%s)" % ",".join("?" * len(expense_ids)), expense_ids)
        _remember_remote(drop=affected)
    return bool(found)


def build_part_expense(tx, index, part, group, people, now_ms):
    """One part of a split transaction as an Expense record. The id is stable per transaction and position, and the
    record carries `partOf` instead of `ledgerIds`, so the Expense app does not mistake one part for the whole row."""
    row = {"id": tx["id"], "timestamp": tx["timestamp"], "amount_minor": int(part["amountMinor"]),
           "merchant_or_payee": tx["merchant_or_payee"]}
    record = build_expense([row], part.get("description"), group, part["payerId"], people, now_ms)
    record["id"] = "led-" + hashlib.sha1(f"{tx['id']}|part|{index}".encode()).hexdigest()[:20]
    record.pop("ledgerId", None)
    record["ledgerIds"] = []
    record["partOf"] = tx["id"]
    record["partIndex"] = index
    return record


def split_expense(transaction_id, parts, now_ms=None):
    """Write one transaction to Expense as several expenses, each part with its own description, group and payer.
    The parts may add up to less than the transaction (the rest is still to add) but never to more."""
    s = settings()
    row = _canonical_row(transaction_id)
    if not row or row["status"] != "ACTIVE":
        raise ExpenseError("Transaction not found")
    if row["id"] not in eligible_rows(honor_other=False):
        raise ExpenseError(_why_not_counted([row]))
    if not parts:
        raise ExpenseError("Add at least one part")
    amounts = [int(p.get("amountMinor") or 0) for p in parts]
    if any(a <= 0 for a in amounts):
        raise ExpenseError("Every part needs an amount")
    if sum(amounts) > int(row["amount_minor"]):
        raise ExpenseError("The parts add up to more than the transaction")
    now_ms = now_ms or int(datetime.now(timezone.utc).timestamp() * 1000)
    tid = row["id"]
    with connection() as conn:
        plain = conn.execute("SELECT expense_id, kind FROM expense_links WHERE transaction_id=?", (tid,)).fetchone()
        together = conn.execute("SELECT COUNT(*) c FROM expense_links WHERE expense_id=?", (plain["expense_id"],)).fetchone()["c"] if plain else 0
    if plain and together > 1:
        raise ExpenseError("This transaction was added together with others; remove that first, then split it")
    records = []
    for attempt in (0, 1):
        groups, people_raw = _groups_people(s, force=attempt == 1)
        people = [{"id": p["id"], "isUser": bool(p.get("isUser"))} for p in people_raw]
        try:
            records = []
            for i, part in enumerate(parts):
                gid = part.get("groupId")
                group = next((g for g in groups if g["id"] == gid), None) if gid else None
                if gid and group is None:
                    raise ExpenseError("That group no longer exists in Expense")
                group = {"id": group["id"], "name": group.get("name") or "",
                         "members": list(group.get("members") or [])} if group else None
                records.append((build_part_expense(row, i, part, group, people, now_ms), group))
        except ExpenseError:
            if attempt == 0:
                continue
            raise
        break
    with connection() as conn:
        old_ids = {r["expense_id"] for r in conn.execute("SELECT expense_id FROM expense_parts WHERE transaction_id=?", (tid,))}
    if plain:  # an earlier whole-transaction entry is replaced by the parts
        _authed(s, lambda h: _upsert(s, h, {"id": plain["expense_id"], "deleted": True, "updatedAt": now_ms}, deleted=True))
        with connection() as conn:
            conn.execute("DELETE FROM expense_links WHERE expense_id=?", (plain["expense_id"],))
    for part, (record, group) in zip(parts, records):
        _count_in_splitwise_if_group_counts([row], part.get("groupId"))
        _authed(s, lambda h, record=record: _upsert(s, h, record))
        if record["id"] not in old_ids:
            apply_expense_to_cache(record, group["name"] if group else "", 1)
    for stale in old_ids - {r["id"] for r, _ in records}:
        _authed(s, lambda h, stale=stale: _upsert(s, h, {"id": stale, "deleted": True, "updatedAt": now_ms}, deleted=True))
    with connection() as conn:
        conn.execute("DELETE FROM expense_parts WHERE transaction_id=?", (tid,))
        for i, (part, (record, _g)) in enumerate(zip(parts, records)):
            conn.execute(
                "INSERT INTO expense_parts(transaction_id,expense_id,position,description,group_id,payer_id,amount_minor,created_at)"
                " VALUES(?,?,?,?,?,?,?,?)",
                (tid, record["id"], i, str(part.get("description") or ""), part.get("groupId"), part["payerId"],
                 int(part["amountMinor"]), now_ms))
        conn.execute("DELETE FROM expense_handled WHERE transaction_id=?", (tid,))
    allocated = sum(amounts)
    if allocated >= int(row["amount_minor"]):
        _remember_remote(add=[tid])
    else:
        _remember_remote(drop=[tid])
    _refresh_in_background()
    return {"status": "ok", "parts": len(parts), "allocatedMinor": allocated,
            "remainingMinor": int(row["amount_minor"]) - allocated}


def split_many_expense(transaction_ids, parts, now_ms=None):
    """The total of several spends written to Expense as several expenses, each with its own description, group and
    payer. The parts must add up to exactly the total; every selected transaction then counts as added.

    The parts are poured over the transactions in time order, so each transaction knows how much of it is covered."""
    s = settings()
    rows, seen = [], set()
    for tid in transaction_ids:
        row = _canonical_row(tid)
        if not row or row["status"] != "ACTIVE":
            raise ExpenseError("Transaction not found")
        if row["id"] not in seen:
            seen.add(row["id"])
            rows.append(row)
    if len(rows) < 2:
        raise ExpenseError("Select at least two transactions to split their total")
    eligible = eligible_rows(honor_other=False)
    if not all(r["id"] in eligible for r in rows):
        raise ExpenseError(_why_not_counted(rows))
    if not parts:
        raise ExpenseError("Add at least one part")
    amounts = [int(p.get("amountMinor") or 0) for p in parts]
    if any(a <= 0 for a in amounts):
        raise ExpenseError("Every part needs an amount")
    rows.sort(key=lambda r: (int(r["timestamp"]), str(r["id"])))
    total = sum(int(r["amount_minor"]) for r in rows)
    if sum(amounts) != total:
        raise ExpenseError("The parts must add up to the total of the selected transactions")
    ids = [r["id"] for r in rows]
    with connection() as conn:
        linked = conn.execute(
            "SELECT 1 FROM expense_links WHERE transaction_id IN (%s) LIMIT 1" % ",".join("?" * len(ids)), ids).fetchone()
    if linked:
        raise ExpenseError("Some of these are already in Expense as a whole entry; remove that first, then split")
    now_ms = now_ms or int(datetime.now(timezone.utc).timestamp() * 1000)

    # Pour the parts over the transactions: shares[part][tx] = how much of that transaction the part covers.
    shares, ri, room = [], 0, int(rows[0]["amount_minor"])
    for amount in amounts:
        left, mine = amount, {}
        while left > 0:
            take = min(left, room)
            mine[rows[ri]["id"]] = mine.get(rows[ri]["id"], 0) + take
            left -= take
            room -= take
            if room == 0 and ri + 1 < len(rows):
                ri += 1
                room = int(rows[ri]["amount_minor"])
        shares.append(mine)

    names = ", ".join(dict.fromkeys(str(r["merchant_or_payee"] or "").strip() for r in rows
                                    if str(r["merchant_or_payee"] or "").strip()))
    bundle_key = "|".join(sorted(ids))
    records = []
    for attempt in (0, 1):
        groups, people_raw = _groups_people(s, force=attempt == 1)
        people = [{"id": p["id"], "isUser": bool(p.get("isUser"))} for p in people_raw]
        try:
            records = []
            for i, part in enumerate(parts):
                gid = part.get("groupId")
                group = next((g for g in groups if g["id"] == gid), None) if gid else None
                if gid and group is None:
                    raise ExpenseError("That group no longer exists in Expense")
                group = {"id": group["id"], "name": group.get("name") or "",
                         "members": list(group.get("members") or [])} if group else None
                synthetic = {"id": ids[0], "timestamp": rows[-1]["timestamp"], "amount_minor": amounts[i],
                             "merchant_or_payee": names}
                record = build_expense([synthetic], part.get("description"), group, part["payerId"], people, now_ms)
                record["id"] = "led-" + hashlib.sha1(f"{bundle_key}|part|{i}".encode()).hexdigest()[:20]
                record.pop("ledgerId", None)
                record["ledgerIds"] = []
                record["partOf"] = ids[0]
                record["partIndex"] = i
                record["partShares"] = shares[i]
                records.append((record, group))
        except ExpenseError:
            if attempt == 0:
                continue
            raise
        break

    _drop_parts(s, ids, now_ms)  # an earlier split of any of these rows is replaced
    new_ids = {r["id"] for r, _ in records}
    for part, (record, group) in zip(parts, records):
        _count_in_splitwise_if_group_counts(rows, part.get("groupId"))
        _authed(s, lambda h, record=record: _upsert(s, h, record))
        if not _landed(s, "expenses", record["id"]):
            raise ExpenseError("Expense did not keep the entry. Nothing was linked; try again.")
        apply_expense_to_cache(record, group["name"] if group else "", 1)
    with connection() as conn:
        for i, (part, (record, _g)) in enumerate(zip(parts, records)):
            for tid, share in shares[i].items():
                conn.execute(
                    "INSERT OR REPLACE INTO expense_parts(transaction_id,expense_id,position,description,group_id,payer_id,"
                    "amount_minor,created_at) VALUES(?,?,?,?,?,?,?,?)",
                    (tid, record["id"], i, str(part.get("description") or ""), part.get("groupId"), part["payerId"],
                     int(share), now_ms))
        for tid in ids:
            conn.execute("DELETE FROM expense_handled WHERE transaction_id=?", (tid,))
    _remember_remote(add=ids)
    _refresh_in_background()
    return {"status": "ok", "parts": len(parts), "transactions": len(ids), "allocatedMinor": total, "remainingMinor": 0}


def mark_handled(transaction_id, handled=True, now_ms=None):
    """Keep a row out of the "not in Expense yet" list (entered by hand, or not meant for Splitwise)."""
    row = _canonical_row(transaction_id)
    if not row:
        raise ExpenseError("Transaction not found")
    with connection() as conn:
        if handled:
            conn.execute("INSERT OR REPLACE INTO expense_handled(transaction_id,created_at) VALUES(?,?)",
                         (row["id"], now_ms or int(datetime.now(timezone.utc).timestamp() * 1000)))
        else:
            conn.execute("DELETE FROM expense_handled WHERE transaction_id=?", (row["id"],))
    return {"status": "ok", "handled": bool(handled)}


def reconcile(rows, linked_ids, handled_ids, since_ms):
    """rows: eligible ledger rows. Returns (linked, handled, missing) for rows on/after since_ms."""
    linked = handled = 0
    missing = []
    for r in sorted((r for r in rows if r["timestamp"] >= since_ms), key=lambda r: r["timestamp"]):
        if r["id"] in handled_ids:
            handled += 1
        elif r["id"] in linked_ids:
            linked += 1
        else:
            missing.append(r)
    return linked, handled, missing


def check(currency="INR", expenses=None):
    s = settings()
    result = {"configured": configured(s), "since": s["from"], "error": None,
              "matched": 0, "handled": 0, "missing": []}
    if not result["configured"]:
        return result
    try:
        expense = fetch_expenses(s) if expenses is None else expenses
        linked_ids = set()
        for e in expense:
            linked_ids.update(e.get("ledgerIds") or ([e["ledgerId"]] if e.get("ledgerId") else []))
        totals = _part_totals_of(expense)
        with connection() as conn:
            if totals:
                linked_ids |= _fully_split(conn, totals)  # a transaction whose parts cover it all is in Expense
            handled_ids = {r["transaction_id"] for r in conn.execute("SELECT transaction_id FROM expense_handled")}
            handled_ids |= {i for pair in _manual_pairs(conn) for i in pair}
        linked, handled, missing = reconcile(
            eligible_rows(currency).values(), linked_ids, handled_ids, track_from_ms(s["from"]))
    except Exception as e:  # a down or misconfigured Expense must never break the audit
        result["error"] = str(e)[:200]
        return result
    result["matched"], result["handled"] = linked, handled
    result["missing"] = list(reversed(missing))
    return result


# Midnight at the start of 18 Dec 2026 (IST): every "not in Expense yet" row before it is cleared once.
_ONE_TIME_SKIP_CUTOFF_MS = 1_797_532_200_000  # 2026-12-18T00:00:00+05:30
_ONE_TIME_SKIP_MARKER = "__one_time_skip_before_2026-12-18"


def skip_missing_before_cutoff(cutoff_ms=_ONE_TIME_SKIP_CUTOFF_MS, marker=_ONE_TIME_SKIP_MARKER):
    """One time: mark every row older than the cutoff that is still missing from Expense as skipped.

    Runs at most once (a marker row remembers it) and only when Expense is configured. Nothing is
    written to the Expense app, and each row can still be un-skipped from the phone."""
    with connection() as conn:
        if conn.execute("SELECT 1 FROM expense_handled WHERE transaction_id=?", (marker,)).fetchone():
            return 0
    if not configured(settings()):
        return 0
    ids = list(dict.fromkeys(missing_ids()["ids"]))
    now = int(datetime.now(timezone.utc).timestamp() * 1000)
    count = 0
    with connection() as conn:
        for start in range(0, len(ids), 500):
            chunk = ids[start:start + 500]
            rows = conn.execute(
                "SELECT id FROM transactions WHERE timestamp<? AND id IN (%s)" % ",".join("?" * len(chunk)),
                [cutoff_ms, *chunk]).fetchall()
            for r in rows:
                conn.execute("INSERT OR IGNORE INTO expense_handled(transaction_id,created_at) VALUES(?,?)", (r["id"], now))
                count += 1
        conn.execute("INSERT OR IGNORE INTO expense_handled(transaction_id,created_at) VALUES(?,?)", (marker, now))
    return count
