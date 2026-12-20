"""Account balances, balance adjustments, card bills and voiding."""

import re
from ..db import connection
from .common import _normalize_account_bank, is_provisional_row, now_ms


def repair_card_prefix_digits():
    """Card credits recorded under the card number's first four digits are moved to the card they belong to.

    A card number like 4035XXXXXXXX8001 names the card by its last digits; an older reading took the first four.
    The statement PDF file names ("4035XXXXXXXX8001_...pdf") say which prefix belongs to which card, so a credit
    on a card the ledger has never heard of, whose digits are such a prefix, is moved to that card. Its balance
    effect is then applied by repair_missing_balance_adjustments().
    """
    pairs = {}
    with connection() as conn:
        for r in conn.execute("SELECT filename FROM gmail_attachments"):
            m = re.search(r"(\d{4})[Xx*]{4,}(\d{4})", r["filename"] or "")
            if m:
                pairs.setdefault(m.group(1), set()).add(m.group(2))
        fixed = 0
        for prefix, lasts in pairs.items():
            if len(lasts) != 1:
                continue
            last = next(iter(lasts))
            if prefix == last:
                continue
            fixed += conn.execute(
                """UPDATE transactions SET account_last4=?
                   WHERE account_type='CREDIT_CARD' AND account_last4=?
                     AND NOT EXISTS (SELECT 1 FROM accounts a WHERE a.account_type='CREDIT_CARD'
                                     AND a.last4=transactions.account_last4)""",
                (last, prefix),
            ).rowcount
    return fixed


def repair_missing_balance_adjustments():
    """Backfill account balances for active transactions missing an adjustment.

    This is safe to run at API startup: each transaction gets at most one
    balance_adjustments row, Gmail/provisional rows are excluded, and manual
    reconciliation timestamps prevent replaying old events into a verified
    balance.
    """
    from types import SimpleNamespace

    with connection() as conn:
        rows = conn.execute(
            """SELECT t.*
               FROM transactions t
               LEFT JOIN balance_adjustments ba ON ba.transaction_id=t.id
               WHERE t.status='ACTIVE'
                 AND ba.transaction_id IS NULL
               ORDER BY t.created_at, t.id"""
        ).fetchall()

        repaired = 0
        for row in rows:
            transaction_id = str(row["id"])
            if transaction_id.startswith("gmail:"):
                continue

            provisional = is_provisional_row(row)
            if provisional:
                continue

            transaction = SimpleNamespace(
                id=transaction_id,
                amountMinor=int(row["amount_minor"]),
                currency=row["currency"],
                type=row["type"],
                paymentMethod=row["payment_method"],
                accountType=row["account_type"],
                bank=row["bank"],
                merchantOrPayee=row["merchant_or_payee"],
                accountLast4=row["account_last4"],
                reference=row["reference"],
                timestamp=int(row["timestamp"]),
                category=row["category"],
                confidence=float(row["confidence"] or 0.0),
            )
            before = conn.execute(
                "SELECT 1 FROM balance_adjustments WHERE transaction_id=?",
                (transaction_id,),
            ).fetchone()
            if before is not None:
                continue

            apply_transaction_to_account(
                conn,
                transaction,
                now_ms(),
                transaction_created_at=int(row["created_at"]),
            )
            after = conn.execute(
                "SELECT 1 FROM balance_adjustments WHERE transaction_id=?",
                (transaction_id,),
            ).fetchone()
            if after is not None:
                repaired += 1

        return repaired


def _auto_provision_bank_account(conn, t, bank, last4, now_ms):
    """Create or complete an unambiguous bank account discovered from a transaction.

    A fresh database has no bank roster because bank identities are user-specific.
    When the first trusted bank transaction arrives, provision the bank account
    only when its identity is unambiguous. Never create a second account merely
    because a later source supplies a last-four for an existing bank account.
    """
    if t.accountType != "BANK_ACCOUNT" or not bank:
        return None

    rows = conn.execute(
        """SELECT id, balance_minor, bill_balance_minor, balance_reconciled_at, bank, last4
           FROM accounts
           WHERE account_type=? AND currency=?
           ORDER BY updated_at DESC""",
        (t.accountType, t.currency),
    ).fetchall()

    bank_rows = [
        row for row in rows
        if _normalize_account_bank(row["bank"]) == bank
    ]

    # Prefer an exact last-four match.
    if last4:
        for row in bank_rows:
            if str(row["last4"] or "").strip() == last4:
                return row

        # If there is exactly one existing account for this bank and it has no
        # last-four yet, enrich that account rather than creating another one.
        blank_identity = [
            row for row in bank_rows
            if not str(row["last4"] or "").strip()
        ]
        if len(blank_identity) == 1:
            account = blank_identity[0]
            conn.execute(
                "UPDATE accounts SET last4=?, updated_at=? WHERE id=?",
                (last4, now_ms, account["id"]),
            )
            return conn.execute(
                """SELECT id, balance_minor, bill_balance_minor,
                          balance_reconciled_at, bank, last4
                   FROM accounts WHERE id=?""",
                (account["id"],),
            ).fetchone()

        # Multiple accounts exist and none identifies this last-four: do not
        # guess which account should receive the transaction.
        if bank_rows:
            return None

    # Without a last-four, do not guess for a transaction that already has
    # a concrete payment method. The legacy balance-matching path only allowed
    # this fallback for UNKNOWN notification rows. Keep that boundary here too:
    # a known UPI/card transaction without a last-four must wait for a stronger
    # account identity rather than applying a second balance adjustment.
    if bank_rows:
        if (
            len(bank_rows) == 1
            and str(getattr(t, "paymentMethod", "") or "").strip().upper() == "UNKNOWN"
        ):
            return bank_rows[0]
        return None

    suffix = last4 or "primary"
    account_id = "bank-" + re.sub(r"[^a-z0-9]+", "-", bank.lower()).strip("-")
    if last4:
        account_id += "-" + last4
    elif suffix != "primary":
        account_id += "-" + suffix

    name = (str(t.bank or "").strip().title() + " Bank").strip()
    conn.execute(
        """INSERT INTO accounts(
            id,name,currency,account_type,bank,last4,opening_balance_minor,
            balance_minor,bill_balance_minor,balance_reconciled_at,updated_at
        ) VALUES(?,?,?,?,?,?,0,0,0,0,?)""",
        (
            account_id,
            name,
            t.currency,
            "BANK_ACCOUNT",
            t.bank,
            last4 or None,
            now_ms,
        ),
    )
    return conn.execute(
        """SELECT id, balance_minor, bill_balance_minor,
                  balance_reconciled_at, bank, last4
           FROM accounts WHERE id=?""",
        (account_id,),
    ).fetchone()


def apply_transaction_to_account(conn, t, applied_at, transaction_created_at=None):
    if t.accountType not in ("BANK_ACCOUNT", "CREDIT_CARD"):
        return

    bank=_normalize_account_bank(t.bank)
    last4=(getattr(t, "accountLast4", None) or getattr(t, "accountLastFour", None) or "").strip()

    # Bank names arrive from different sources as "AXIS", "AXIS BANK", etc.
    # Match by normalized identity instead of requiring byte-for-byte equality.
    query="""
        SELECT id, balance_minor, bill_balance_minor, balance_reconciled_at, bank, last4
        FROM accounts
        WHERE account_type=?
          AND currency=?
          AND TRIM(COALESCE(last4,''))=?
        ORDER BY updated_at DESC
    """
    candidates=conn.execute(query,(t.accountType,t.currency,last4)).fetchall()

    account=None
    for candidate in candidates:
        candidate_bank=_normalize_account_bank(candidate["bank"])
        if candidate_bank == bank:
            account=candidate
            break

    # Gmail/notification alerts can sometimes identify the issuing bank but
    # omit the account last-four. When there is exactly one configured account
    # for that bank/type/currency, use that unambiguous identity instead of
    # dropping the balance adjustment. Never guess when multiple matching
    # accounts exist.
    if (
        account is None
        and not last4
        and bank
        and (
            str(getattr(t, "paymentMethod", "") or "").strip().upper() == "UNKNOWN"
            or _is_bill_payment(t)
        )
    ):
        fallback = conn.execute(
            """
            SELECT id, balance_minor, bill_balance_minor, balance_reconciled_at, bank, last4
            FROM accounts
            WHERE account_type=?
              AND currency=?
            ORDER BY updated_at DESC
            """,
            (t.accountType, t.currency),
        ).fetchall()
        bank_matches = [
            row for row in fallback
            if _normalize_account_bank(row["bank"]) == bank
        ]
        # A bill payment can only go to a card that owes something, which
        # settles the issuer with several cards when just one of them does.
        if len(bank_matches) > 1 and _is_bill_payment(t) and t.accountType == "CREDIT_CARD":
            owing = [row for row in bank_matches if int(row["balance_minor"] or 0) > 0]
            if len(owing) == 1:
                bank_matches = owing
        if len(bank_matches) == 1:
            account = bank_matches[0]

    # If the transaction has no bank name, only use an unambiguous account
    # with the same type/currency/last4.
    if account is None and not bank and len(candidates) == 1:
        account=candidates[0]

    if not account:
        account = _auto_provision_bank_account(conn, t, bank, last4, applied_at)

    if not account:
        return

    # A manual balance edit is a reconciliation point. Transactions that
    # already existed before that reconciliation are assumed to be included in
    # the manually verified balance. A genuinely new transaction discovered
    # after reconciliation must still affect the balance even when its bank
    # event timestamp is older because the notification/email arrived late.
    reconciled_at = int(account["balance_reconciled_at"] or 0)
    created_at = int(transaction_created_at or applied_at)
    event_at = int(t.timestamp)
    # A manual reconciliation must ignore genuinely historical rows discovered
    # later. We still allow a recent bank event whose notification/email arrived
    # after reconciliation; this covers the real late-Gmail case without
    # replaying arbitrarily old transactions into a verified balance.
    # A real bank event timestamp is epoch milliseconds. Keep the
    # "discovered after reconciliation" exception for plausible transaction
    # timestamps, while rejecting obviously synthetic/invalid ancient values.
    # This also preserves late-email/SMS ingestion of legitimate older events.
    min_plausible_event_ms = 946684800000  # 2000-01-01
    if reconciled_at and event_at <= reconciled_at:
        if created_at <= reconciled_at:
            return
        # Statement rows are history by nature: a statement imported after a
        # manual balance edit describes days the verified balance already
        # covers, so it must never be replayed into it (the "late e-mail"
        # exception above is for single alerts, not whole statements).
        if str(t.id).startswith("statement:"):
            return
        if event_at < min_plausible_event_ms:
            return

    # Bank account balance: DEBIT decreases it, CREDIT increases it.
    # Credit card balance is the amount owed (outstanding): a card spend
    # (DEBIT) increases it and a payment/refund (CREDIT) decreases it.
    if t.type == "DEBIT":
        delta = t.amountMinor if t.accountType == "CREDIT_CARD" else -t.amountMinor
    elif t.type == "CREDIT":
        delta = -t.amountMinor if t.accountType == "CREDIT_CARD" else t.amountMinor
    else:
        return

    inserted=conn.execute(
        """INSERT OR IGNORE INTO balance_adjustments
           (transaction_id,account_id,delta_minor,applied_at)
           VALUES(?,?,?,?)""",
        (t.id,account["id"],delta,applied_at)
    )
    if inserted.rowcount:
        conn.execute(
            "UPDATE accounts SET balance_minor=balance_minor+?, updated_at=? WHERE id=?",
            (delta,applied_at,account["id"])
        )

        # Keep the statement bill separate from live/unbilled card spend.
        # Card debits are new spend and therefore do not increase the bill
        # bucket. Card credits (bill payments, refunds, etc.) reduce the bill
        # bucket first; any amount beyond the bill reduces live spend.
        if t.accountType == "CREDIT_CARD" and t.type == "CREDIT":
            conn.execute(
                """UPDATE accounts
                   SET bill_balance_minor=MAX(0, COALESCE(bill_balance_minor,0)-?)
                 WHERE id=?""",
                (t.amountMinor, account["id"])
            )
            # A bill payment locks the bill: re-reading the statement it paid
            # must not put the paid amount back. A later statement (observed
            # after the payment) is a new cycle and still applies.
            if _is_bill_payment(t):
                conn.execute(
                    "UPDATE accounts SET bill_locked_at=MAX(COALESCE(bill_locked_at,0),?) WHERE id=?",
                    (min(event_at, now_ms()), account["id"]),
                )


def _is_bill_payment(t):
    category = str(getattr(t, "category", "") or "").strip().upper()
    merchant = str(getattr(t, "merchantOrPayee", "") or "").lower()
    return category == "BILL_PAYMENT" or "bill payment" in merchant


_BILL_SOURCE_PRIORITY = {
    "GMAIL_STATEMENT_PDF": 400,
    "GMAIL": 300,
    "SMS": 200,
    # CRED's WhatsApp "smart statement" / due-date messages quote the bank's own bill amount. They rank below
    # the statement e-mail, PDF and SMS, but above the short Gmail notification text.
    "WHATSAPP_NOTIFICATION": 150,
    "GMAIL_NOTIFICATION": 100,
}
_SAME_STATEMENT_WINDOW_MS = 24 * 60 * 60 * 1000


def _bill_priority(source_type):
    return _BILL_SOURCE_PRIORITY.get(str(source_type).upper(), 0)


def _upsert_bill_evidence(conn, bill, source_type, source_key, bank, last4, last2, amount, observed_at, confidence):
    """Record the evidence row.

    Re-reading the same source (same message/attachment) with a corrected
    parser must replace its earlier amount; keeping the first value made a
    mis-parsed bill permanent. A changed amount is re-applied.
    """
    conn.execute(
        """INSERT INTO card_bill_evidence
           (id,source_type,source_key,observed_at,amount_minor,currency,bank,
            account_last4,account_last2,confidence,applied,created_at)
           VALUES(?,?,?,?,?,?,?,?,?,?,0,?)
           ON CONFLICT(source_type,source_key) DO UPDATE SET
             observed_at=excluded.observed_at,
             amount_minor=excluded.amount_minor,
             bank=excluded.bank,
             account_last4=excluded.account_last4,
             account_last2=excluded.account_last2,
             confidence=excluded.confidence,
             applied=CASE WHEN card_bill_evidence.amount_minor IS excluded.amount_minor
                          THEN card_bill_evidence.applied ELSE 0 END""",
        (
            f"card-bill:{source_type}:{source_key}",
            source_type,
            source_key,
            observed_at,
            amount,
            bill.get("currency") or "INR",
            bank,
            last4,
            last2,
            confidence,
            now_ms(),
        ),
    )


def _find_bill_card(conn, bill, bank, last4, last2):
    """Find the configured card.

    Prefer a full last-4 match; fall back to a unique visible last-two suffix
    from statement notifications.
    """
    account = None
    if last4:
        account = conn.execute(
            """SELECT id,balance_minor,bill_balance_minor,balance_reconciled_at,bill_locked_at,opening_balance_minor
               FROM accounts
               WHERE account_type='CREDIT_CARD' AND currency=?
                 AND UPPER(TRIM(COALESCE(bank,'')))=?
                 AND TRIM(COALESCE(last4,''))=?
               ORDER BY updated_at DESC LIMIT 1""",
            (bill.get("currency") or "INR", bank or "", last4),
        ).fetchone()

    if not account and last2:
        candidates = conn.execute(
            """SELECT id,balance_minor,bill_balance_minor,balance_reconciled_at,bill_locked_at,opening_balance_minor,last4
               FROM accounts
               WHERE account_type='CREDIT_CARD' AND currency=?
                 AND UPPER(TRIM(COALESCE(bank,'')))=?
                 AND substr(TRIM(COALESCE(last4,'')),-2)=?
               ORDER BY updated_at DESC""",
            (bill.get("currency") or "INR", bank or "", last2),
        ).fetchall()
        if len(candidates) == 1:
            account = candidates[0]
    return account


def _previous_applied_bill(conn, account, bill, bank, source_type, source_key, observed_at):
    """The strongest already-applied evidence about the same statement, if any."""
    previous = conn.execute(
        """SELECT e.source_type,e.amount_minor,e.observed_at
           FROM card_bill_evidence e
           JOIN accounts a ON a.id=?
           WHERE e.applied=1
             AND NOT (e.source_type=? AND e.source_key=?)
             AND e.currency=?
             AND UPPER(TRIM(COALESCE(e.bank,'')))=?
             AND (
                  (e.account_last4 IS NOT NULL AND TRIM(e.account_last4)=TRIM(a.last4))
                  OR (e.account_last2 IS NOT NULL AND substr(TRIM(COALESCE(a.last4,'')),-2)=TRIM(e.account_last2))
             )
           ORDER BY e.observed_at DESC
           LIMIT 1""",
        (account["id"], source_type, source_key, bill.get("currency") or "INR", bank or ""),
    ).fetchone()

    # A statement from a later billing cycle simply replaces the previous
    # one: the totals differ every month and that is not a conflict. The
    # priority/conflict rules only compare evidence about the same statement.
    if previous and int(previous["observed_at"]) < observed_at - _SAME_STATEMENT_WINDOW_MS:
        return None
    return previous


def _queue_bill_conflict(conn, account, bank, previous, amount, observed_at):
    # Same-tier disagreement is a review condition. Do not silently choose
    # one source.
    review_id = "CARD_BILL_CONFLICT:" + account["id"] + ":" + str(observed_at)
    conn.execute(
        """INSERT OR IGNORE INTO review_queue
           (id,kind,transaction_id,evidence_id,reason,status,created_at)
           VALUES(?,?,NULL,NULL,?,'OPEN',?)""",
        (
            review_id,
            "CARD_BILL_CONFLICT",
            f"Card bill disagreement for {bank} {account['id']}: {previous['amount_minor']} vs {amount}",
            now_ms(),
        ),
    )


def _blocked_bill_result(conn, account, bill, bank, source_type, source_key, amount, observed_at):
    """Why this bill must not be applied, as the API result, or None if it may be.

    A bill payment locks the bill: a statement observed on or before the
    payment is the one that was paid, so re-reading it must not override the
    paid-down bill; a newer statement still applies. Changing the bill by hand
    locks it the same way, so a re-read of the statement already on file does
    not put a paid bill back. Otherwise a weaker source cannot overwrite a stronger one, and two
    equally strong sources that disagree go to Review.
    """
    locked_at = int(account["bill_locked_at"] or 0)
    if locked_at and observed_at <= locked_at:
        return {
            "status": "RETAINED_BILL_LOCKED",
            "accountId": account["id"],
            "sourceType": source_type,
        }

    previous = _previous_applied_bill(conn, account, bill, bank, source_type, source_key, observed_at)
    if not previous or amount == previous["amount_minor"]:
        return None

    priority = _bill_priority(source_type)
    previous_priority = _bill_priority(previous["source_type"])
    if priority < previous_priority:
        return {
            "status": "RETAINED_LOWER_PRIORITY",
            "accountId": account["id"],
            "currentBillMinor": previous["amount_minor"],
            "receivedBillMinor": amount,
            "sourceType": source_type,
        }
    if priority == previous_priority:
        _queue_bill_conflict(conn, account, bank, previous, amount, observed_at)
        return {
            "status": "REVIEW",
            "reason": "same_priority_bill_conflict",
            "accountId": account["id"],
        }
    return None


def _raise_outstanding_to_bill(conn, account, bill_value, observed_at):
    """What is owed in total cannot be less than the printed bill plus what was
    spent after the e-mail arrived.

    If the tracked outstanding is lower (spends the app never saw), raise it so
    Active Spend starts at the real post-bill spend instead of going negative.
    This only runs when a bill is applied: a later payment or refund can still
    take Active Spend negative, and a payment locks the bill against re-reading.
    """
    after = conn.execute(
        """SELECT COALESCE(SUM(ba.delta_minor),0) v
           FROM balance_adjustments ba JOIN transactions t ON t.id=ba.transaction_id
           WHERE ba.account_id=? AND t.timestamp>?""",
        (account["id"], observed_at),
    ).fetchone()["v"]
    required = bill_value + max(int(after), 0)
    shortfall = required - int(account["balance_minor"] or 0)
    if shortfall > 0:
        conn.execute(
            """UPDATE accounts
               SET balance_minor=balance_minor+?,
                   opening_balance_minor=COALESCE(opening_balance_minor,0)+?
             WHERE id=?""",
            (shortfall, shortfall, account["id"]),
        )


def _apply_bill(conn, account, bill_value, observed_at, source_type, source_key):
    # The bill is a separate statement/debt bucket. It is not capped by the
    # signed live card balance, which follows the invariant sign convention.
    conn.execute(
        "UPDATE accounts SET bill_balance_minor=?, updated_at=? WHERE id=?",
        (bill_value, now_ms(), account["id"]),
    )
    _raise_outstanding_to_bill(conn, account, bill_value, observed_at)
    conn.execute(
        "UPDATE card_bill_evidence SET applied=1 WHERE source_type=? AND source_key=?",
        (source_type, source_key),
    )


def sync_card_bill(bill):
    """Record bill evidence and apply only the strongest confirmed bill amount.

    Source precedence:
      Gmail/full statement email or PDF > SMS > notification.
    Lower-priority evidence is retained but cannot overwrite a stronger
    conflicting bill amount.
    """
    source_type = str(bill.get("sourceType") or "").upper()
    source_key = str(bill.get("sourceKey") or "")
    bank = (bill.get("bank") or "").strip().upper() or None
    last4 = (bill.get("accountLast4") or "").strip() or None
    last2 = (bill.get("accountLast2") or "").strip() or None
    amount = bill.get("amountMinor")
    amount = int(amount) if amount is not None else None
    observed_at = int(bill.get("timestamp") or now_ms())
    confidence = float(bill.get("confidence") or 0.0)
    if not source_key or amount is None or amount < 0:
        return {"status": "IGNORED", "reason": "missing_bill_amount_or_source"}

    with connection() as conn:
        _upsert_bill_evidence(
            conn, bill, source_type, source_key, bank, last4, last2,
            amount, observed_at, confidence,
        )

        account = _find_bill_card(conn, bill, bank, last4, last2)
        if not account:
            return {"status": "REVIEW", "reason": "card_not_found", "bank": bank, "last4": last4, "last2": last2}

        blocked = _blocked_bill_result(
            conn, account, bill, bank, source_type, source_key, amount, observed_at
        )
        if blocked:
            return blocked

        _apply_bill(conn, account, amount, observed_at, source_type, source_key)
        return {
            "status": "APPLIED",
            "accountId": account["id"],
            "billBalanceMinor": amount,
            "sourceType": source_type,
        }


def void_transaction(transaction_id):
    with connection() as conn:
        tx=conn.execute(
            "SELECT id,status,type,account_type,category,amount_minor,currency FROM transactions WHERE id=?",
            (transaction_id,)
        ).fetchone()
        if not tx:
            return {"status":"NOT_FOUND","transactionId":transaction_id}
        if tx["status"]=="VOIDED":
            return {"status":"ALREADY_VOIDED","transactionId":transaction_id}

        adjustment=conn.execute(
            "SELECT account_id,delta_minor FROM balance_adjustments WHERE transaction_id=?",
            (transaction_id,)
        ).fetchone()

        if adjustment:
            conn.execute(
                "UPDATE accounts SET balance_minor=balance_minor-?, updated_at=? WHERE id=?",
                (adjustment["delta_minor"], now_ms(), adjustment["account_id"])
            )
            conn.execute(
                "DELETE FROM balance_adjustments WHERE transaction_id=?",
                (transaction_id,)
            )

        # The Splitwise value is derived from the ledger; the voided row drops out of it.
        conn.execute(
            "UPDATE transactions SET status='VOIDED' WHERE id=?",
            (transaction_id,)
        )
        return {
            "status":"VOIDED",
            "transactionId":transaction_id,
            "reversedAdjustment": bool(adjustment)
        }


def _resolve_canonical_row(conn, transaction_id):
    row = conn.execute("SELECT * FROM transactions WHERE id=?", (transaction_id,)).fetchone()
    hops = 0
    while row is not None and row["duplicate_of"] and hops < 5:
        row = conn.execute("SELECT * FROM transactions WHERE id=?", (row["duplicate_of"],)).fetchone()
        hops += 1
    return row


def balances():
    with connection() as conn:
        return [dict(r) for r in conn.execute("SELECT * FROM accounts ORDER BY name").fetchall()]


def set_balance(account_id,name,currency,account_type,bank,last4,balance_minor,bill_balance_minor=None):
    with connection() as conn:
        adjustment_total=conn.execute(
            "SELECT COALESCE(SUM(delta_minor),0) value FROM balance_adjustments WHERE account_id=?",
            (account_id,)
        ).fetchone()["value"]

        existing=conn.execute(
            "SELECT bill_balance_minor FROM accounts WHERE id=?",
            (account_id,)
        ).fetchone()

        if account_type == "CREDIT_CARD":
            if bill_balance_minor is None:
                bill_value = (
                    int(existing["bill_balance_minor"])
                    if existing and existing["bill_balance_minor"] is not None
                    else int(balance_minor)
                )
            else:
                bill_value = max(0, int(bill_balance_minor))  # Active Spend (balance - bill) may be negative: a credit
        else:
            bill_value = 0

        # Manual entry is an explicit reconciliation of the live balance.
        # Preserve the transaction-derived opening snapshot, but establish a
        # timestamp so transactions discovered later with older event times do
        # not retroactively change this manually verified balance.
        opening_balance=balance_minor-adjustment_total
        reconciled_at=now_ms()
        # Changing the bill by hand is a statement about the bill as of now: a
        # re-read of the statement already on file must not put the old amount
        # back (a paid bill came back this way). A newer statement still applies.
        bill_changed = (
            account_type == "CREDIT_CARD"
            and bill_balance_minor is not None
            and (existing is None or existing["bill_balance_minor"] is None
                 or int(existing["bill_balance_minor"]) != bill_value)
        )
        bill_locked_at = reconciled_at if bill_changed else 0
        conn.execute("""INSERT INTO accounts(
            id,name,currency,account_type,bank,last4,opening_balance_minor,balance_minor,bill_balance_minor,balance_reconciled_at,updated_at,bill_locked_at
        ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
        ON CONFLICT(id) DO UPDATE SET
            name=excluded.name,
            currency=excluded.currency,
            account_type=excluded.account_type,
            bank=excluded.bank,
            last4=excluded.last4,
            opening_balance_minor=excluded.opening_balance_minor,
            balance_minor=excluded.balance_minor,
            bill_balance_minor=excluded.bill_balance_minor,
            balance_reconciled_at=excluded.balance_reconciled_at,
            updated_at=excluded.updated_at,
            bill_locked_at=MAX(COALESCE(accounts.bill_locked_at,0), excluded.bill_locked_at)""",
        (account_id,name,currency,account_type,bank,last4,opening_balance,balance_minor,bill_value,reconciled_at,reconciled_at,bill_locked_at))


def add_receivable(item):
    with connection() as conn:
        conn.execute("""INSERT OR IGNORE INTO splitwise_receivables
        (id,description,amount_minor,currency,splitwise_expense_id,status,created_at)
        VALUES(?,?,?,?,?,'OPEN',?)""",
        (item["id"],item["description"],item["amount_minor"],item["currency"],item.get("splitwise_expense_id"),now_ms()))


# Cards the user removed from the Credit Cards list. Only an account that was never used is deleted.
_REMOVED_CARDS = (("ICICI", "6002"), ("ICICI", "9001"))


def remove_unused_listed_cards():
    """Delete the listed cards when they hold nothing: zero balance, zero bill and no balance adjustment ever.

    A card with history is left alone (its transactions would lose their account), so this is safe at startup."""
    removed = 0
    with connection() as conn:
        for bank, last4 in _REMOVED_CARDS:
            for a in conn.execute(
                "SELECT id,balance_minor,bill_balance_minor FROM accounts "
                "WHERE account_type='CREDIT_CARD' AND last4=? AND UPPER(COALESCE(bank,name)) LIKE ?",
                (last4, f"%{bank}%"),
            ).fetchall():
                used = conn.execute("SELECT 1 FROM balance_adjustments WHERE account_id=? LIMIT 1", (a["id"],)).fetchone()
                if int(a["balance_minor"]) == 0 and int(a["bill_balance_minor"]) == 0 and not used:
                    conn.execute("DELETE FROM accounts WHERE id=?", (a["id"],))
                    removed += 1
    return removed
