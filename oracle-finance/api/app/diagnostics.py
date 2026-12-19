"""A read-only page for looking at what the server holds for the newest transactions (opened in a phone browser)."""
from datetime import datetime, timedelta, timezone
from html import escape

from .db import connection
from .expense_check import link_info, missing_ids

IST = timezone(timedelta(hours=5, minutes=30))


def recent_rows(limit=30):
    with connection() as conn:
        return [dict(r) for r in conn.execute(
            """SELECT id, timestamp, amount_minor, type, merchant_or_payee, bank, account_last4, payment_method,
                      reference, status, duplicate_of, category, created_at
               FROM transactions ORDER BY timestamp DESC LIMIT ?""", (int(limit),))]


def _short_entry(info):
    """One entry can carry many transactions and a long multi-line description: show its first line only."""
    lines = [ln.strip() for ln in str(info.get("description") or "").splitlines() if ln.strip()]
    first = lines[0] if lines else "(no description)"
    more = f" +{len(lines) - 1} more lines" if len(lines) > 1 else ""
    together = int(info.get("together") or 1)
    return f"{first}{more}" + (f" [{together} transactions in this entry]" if together > 1 else "")


def report(limit=30):
    listed = set(missing_ids().get("ids", []))
    rows = []
    for r in recent_rows(limit):
        info = link_info(r["id"])
        rows.append({
            **r,
            "dot": r["id"] in listed,
            "eligible": bool(info.get("eligible")),
            "linked": bool(info.get("linked")),
            "handled": bool(info.get("handled")),
            "note": info.get("note") or "",
            "entry": _short_entry(info) if info.get("linked") else "",
        })
    return rows


def page(limit=30):
    def when(ms):
        return datetime.fromtimestamp(int(ms) / 1000, IST).strftime("%d %b %H:%M")
    head = ["time", "amount", "who", "account", "status", "dup of", "ref", "dot?", "addable", "linked", "skipped", "note", "id"]
    body = []
    for r in report(limit):
        sign = "+" if r["type"] == "CREDIT" else "-"
        cells = [when(r["timestamp"]), f"{sign}{r['amount_minor'] / 100:,.2f}", r["merchant_or_payee"] or "",
                 f"{r['bank'] or ''} {r['account_last4'] or ''} {r['payment_method'] or ''}", r["status"],
                 r["duplicate_of"] or "", r["reference"] or "", "DOT" if r["dot"] else "-",
                 "yes" if r["eligible"] else "no", "yes" if r["linked"] else "no",
                 "yes" if r["handled"] else "no", r["note"], r["id"]]
        body.append("<tr>" + "".join(f"<td>{escape(str(c))}</td>" for c in cells) + "</tr>")
    return ("<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>"
            "<style>body{font:12px sans-serif}td,th{border:1px solid #bbb;padding:2px 4px;white-space:nowrap}"
            "table{border-collapse:collapse}</style><h3>Newest transactions on the server</h3><table><tr>"
            + "".join(f"<th>{h}</th>" for h in head) + "</tr>" + "".join(body) + "</table>")


def text(limit=30):
    """The same list as plain lines, for a dialog in the Finance app."""
    out = []
    for r in report(limit):
        sign = "+" if r["type"] == "CREDIT" else "-"
        when = datetime.fromtimestamp(int(r["timestamp"]) / 1000, IST).strftime("%d %b %H:%M")
        out.append(
            f"{when} {sign}{r['amount_minor'] / 100:,.2f} {r['merchant_or_payee'] or '?'}\n"
            f"  {r['bank'] or ''} {r['account_last4'] or ''} {r['status']}"
            f"{' dup-of ' + r['duplicate_of'] if r['duplicate_of'] else ''}"
            f" | {'DOT' if r['dot'] else 'no dot'} | addable {'yes' if r['eligible'] else 'no'}"
            f" linked {'yes' if r['linked'] else 'no'} skipped {'yes' if r['handled'] else 'no'}\n"
            f"  {r['note'] or '-'}\n"
            f"{'  entry: ' + r['entry'] + chr(10) if r['entry'] else ''}  id {r['id']}")
    return _mail_block() + "\n\n".join(out)


def _mail_block(limit=10):
    """What the last e-mail scans did with the newest bank e-mails (a missing e-mail is listed as such)."""
    from .db import connection
    lines = []
    with connection() as conn:
        rows = conn.execute(
            "SELECT id,sender,subject,status,internal_date FROM gmail_messages ORDER BY internal_date DESC LIMIT ?",
            (limit,)).fetchall()
        for m in rows:
            tx = conn.execute(
                """SELECT t.id,t.status,t.duplicate_of,t.amount_minor FROM evidence e
                   JOIN transactions t ON t.id=e.transaction_id OR t.id=e.matched_transaction_id
                   WHERE e.source_type='GMAIL' AND (e.source_id=? OR e.source_id LIKE 'imap:%:' || ?) LIMIT 1""",
                (m["id"], m["id"])).fetchone()
            when = datetime.fromtimestamp(int(m["internal_date"] or 0) / 1000, IST).strftime("%d %b %H:%M")
            made = (f"-> {tx['id'][:14]} {tx['status']}" + (f" copy of {tx['duplicate_of'][:14]}" if tx["duplicate_of"] else "")
                    if tx else "-> no transaction")
            lines.append(f"{when} {m['status']} {(m['subject'] or '')[:48]}\n  {made}")
    if not lines:
        return "E-mails: none stored yet\n\n"
    return "RECENT E-MAILS\n" + "\n".join(lines) + "\n\nTRANSACTIONS\n"
