import hmac, os
from datetime import datetime, timezone
from typing import Optional
from fastapi import FastAPI, Header, HTTPException
from fastapi.responses import FileResponse, HTMLResponse, PlainTextResponse
from pydantic import BaseModel, Field
from .db import init_db
from .ledger import *
from .reconcile import reconcile_all
from .expense_check import (
    ExpenseError,
    add_expense as expense_add_expense,
    split_expense as expense_split_expense,
    split_many_expense as expense_split_many,
    check as expense_check,
    link_info as expense_link_info,
    mark_handled as expense_mark_handled,
    pair_card_payment as expense_pair_card_payment,
    unpair_card_payment as expense_unpair_card_payment,
    card_payment_pairs as expense_card_payment_pairs,
    options as expense_options,
    cached_balances as expense_balances,
    set_group_counted as expense_set_group_counted,
    refresh_balances as expense_refresh_balances,
    remove_expense as expense_remove_expense,
    warm as expense_warm,
    linked_ids as expense_linked_ids,
    missing_ids as expense_missing_ids,
    auto_added_report as expense_auto_added,
)
from .splitwise import (
    create_for_transaction,
    enabled as splitwise_enabled,
    current_user as splitwise_user,
    groups as splitwise_groups,
    sync_receivables,
)
from . import app_release
from .sheets_snapshot import get_snapshot
from .gmail_auth import (
    auth_url as gmail_auth_url,
    finish_callback as gmail_finish,
    sync as gmail_sync,
)

app=FastAPI(title="Oracle Finance API",version="1.0.0")
init_db()
repair_card_prefix_digits()
repair_missing_balance_adjustments()

# Repair the existing ledger once at startup as well as on every sync. This is
# important for transfers that were already stored before the reference-aware
# matcher was deployed; the first API restart should correct their Splitwise
# contribution without requiring a new bank SMS.
repair_duplicate_transactions()
match_internal_transfers()
migrate_foreign_currency_rows()
migrate_splitwise_other_optout()
migrate_splitwise_salary_optout()
migrate_splitwise_cashback_optout()
migrate_splitwise_statement_rule()
migrate_gmail_default_category()
migrate_card_bill_reread()
migrate_statement_reconciled_reversal()
migrate_card_bill_pdf_rederive()
migrate_remove_closed_card("ICICI", "6002")
migrate_remove_closed_card("ICICI", "9001")
# Splitwise is a materialized view of the canonical bank/card ledger.
# Rebuild it after startup repairs so legacy incremental drift is corrected
# immediately and every app reopen starts from the same source of truth.
rebuild_manual_splitwise_total()
# Sign in to the Expense app and read its groups/people in the background, so the first Add is already quick.
import threading as _threading
_threading.Thread(target=expense_warm, daemon=True).start()


def _one_time_skip_old_dots():
    from .expense_check import skip_missing_before_cutoff
    try:
        skip_missing_before_cutoff()
    except Exception:
        pass  # tried again on the next start; the marker is only written when it completes


_threading.Thread(target=_one_time_skip_old_dots, daemon=True).start()

class SyncTransaction(BaseModel):
    id:str; amountMinor:int; currency:str; type:str; paymentMethod:str; accountType:str
    bank:Optional[str]=None; merchantOrPayee:Optional[str]=None; accountLast4:Optional[str]=None
    reference:Optional[str]=None; timestamp:int; category:str; confidence:float

class SyncInternalTransferCandidate(BaseModel):
    debitTransactionId:str
    creditTransactionId:str
    amountMinor:int
    currency:str="INR"
    timeDifferenceMillis:int=0
    matchType:str="AMOUNT_TIME"

class SyncEvidence(BaseModel):
    id:str; sourceType:str; sourceId:str; status:str; observedAt:int
    transactionId:Optional[str]=None; matchedTransactionId:Optional[str]=None
    amountMinor:Optional[int]=None; currency:Optional[str]=None; direction:Optional[str]=None
    bankProvider:Optional[str]=None; accountLast4:Optional[str]=None; reference:Optional[str]=None
    contentHash:Optional[str]=None; confidence:Optional[float]=None

class SyncCardBill(BaseModel):
    sourceType:str
    sourceKey:str
    timestamp:int
    amountMinor:Optional[int]=None
    currency:str="INR"
    bank:Optional[str]=None
    accountLast4:Optional[str]=None
    accountLast2:Optional[str]=None
    confidence:float=0.0

class SyncRequest(BaseModel):
    version:int=Field(ge=1); transactions:list[SyncTransaction]=[]; evidence:list[SyncEvidence]=[]
    internalTransferCandidates:list[SyncInternalTransferCandidate]=[]
    voidedTransactionIds:list[str]=[]
    cardBills:list[SyncCardBill]=[]

class BalanceRequest(BaseModel):
    id:str; name:str; currency:str="INR"; accountType:str; bank:Optional[str]=None; last4:Optional[str]=None
    balanceMinor:int
    billBalanceMinor:Optional[int]=None

class ReceivableRequest(BaseModel):
    id:str; description:str; amountMinor:int; currency:str="INR"; splitwiseExpenseId:Optional[str]=None

class ManualSplitwiseTotalRequest(BaseModel):
    amountMinor:int=Field(ge=0)
    currency:str="INR"

class RuleRequest(BaseModel):
    id:str; merchantPattern:str; groupId:int; splitMode:str="EQUAL"; userSharesJson:Optional[str]=None; enabled:bool=True

def require_token(token:str):
    expected=os.getenv("SYNC_API_TOKEN","").strip()
    if not expected or not token or not hmac.compare_digest(token,expected):
        raise HTTPException(status_code=401,detail="unauthorized")

@app.get("/api/v1/app/version")
def app_version(x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    info=app_release.latest()
    if not info: raise HTTPException(status_code=404,detail="no build published")
    return info

@app.get("/api/v1/app/apk")
def app_apk(x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    path=app_release.apk_path()
    if not path: raise HTTPException(status_code=404,detail="no build published")
    return FileResponse(path,media_type="application/vnd.android.package-archive",filename="FinanceApp.apk")

@app.get("/health")
def health(): return {"status":"ok","service":"oracle-finance","version":"1.0.0"}

@app.post("/api/v1/sync")
def sync(payload:SyncRequest,x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    if payload.version!=1: raise HTTPException(400,"unsupported sync contract version")
    new_t=sum(sync_transaction(t, category_edit=True) for t in payload.transactions)
    new_e=sum(sync_evidence(e) for e in payload.evidence)
    bill_results=[]
    for bill in payload.cardBills:
        bill_results.append(sync_card_bill({
            "sourceType": bill.sourceType,
            "sourceKey": bill.sourceKey,
            "timestamp": bill.timestamp,
            "amountMinor": bill.amountMinor,
            "currency": bill.currency,
            "bank": bill.bank,
            "accountLast4": bill.accountLast4,
            "accountLast2": bill.accountLast2,
            "confidence": bill.confidence,
        }))

    voided=0
    for transaction_id in payload.voidedTransactionIds:
        result=void_transaction(transaction_id)
        if result.get("status") in ("VOIDED","ALREADY_VOIDED"):
            voided += 1
    for t in payload.transactions:
        reconcile_duplicate_transaction(t.id)
    # Collapse safe same-side duplicates before downstream transfer/Splitwise
    # processing, so a duplicate can never create a second expense or transfer.
    repair_duplicate_transactions()
    repair_card_prefix_digits()
    repair_missing_balance_adjustments()

    # Android may already have identified the two own-account legs locally.
    # Oracle confirms the pair against its canonical ledger before Splitwise
    # expenses are created. This also makes a late-arriving second leg able to
    # retroactively neutralize the first leg.
    candidate_results = apply_internal_transfer_candidates([
        {
            "debitTransactionId": c.debitTransactionId,
            "creditTransactionId": c.creditTransactionId,
            "amountMinor": c.amountMinor,
            "currency": c.currency,
            "timeDifferenceMillis": c.timeDifferenceMillis,
            "matchType": c.matchType,
        }
        for c in payload.internalTransferCandidates
    ])

    # The server-side matcher remains authoritative for candidates discovered
    # without Android assistance (for example Gmail-only reconciliation).
    reconcile_all()

    # Rebuild from final canonical bank/card movements. This is intentionally
    # after duplicate repair and transfer matching so retries are idempotent.
    rebuild_manual_splitwise_total()

    # Splitwise expense creation happens only after internal transfers have
    # been classified, so an own-account debit can never create an expense
    # before its matching credit is recognized.
    for t in payload.transactions:
        row=next((x for x in list_transactions(1000) if x["id"]==t.id),None)
        if row and not row.get("duplicate_of"): create_for_transaction(row)

    return {"acceptedTransactions":new_t,"acceptedEvidence":new_e,
            "duplicateTransactions":len(payload.transactions)-new_t,
            "duplicateEvidence":len(payload.evidence)-new_e,
            "voidedTransactions":voided,
            "cardBillResults":bill_results,
            "internalTransferCandidates":candidate_results,
            "serverTime":int(datetime.now(timezone.utc).timestamp()*1000)}

@app.get("/api/v1/sheets/snapshot")
def sheets_snapshot(x_sheets_token: str = Header(default="")):
    return get_snapshot(x_sheets_token)

@app.get("/api/v1/accounts")
def get_accounts(x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return {"accounts":balances()}

@app.put("/api/v1/accounts/{account_id}/balance")
def update_balance(account_id:str,payload:BalanceRequest,x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    if account_id!=payload.id: raise HTTPException(400,"account id mismatch")
    if payload.accountType == "CREDIT_CARD" and payload.billBalanceMinor is not None:
        # Active Spend (outstanding - bill) may be negative after an overpayment or refund.
        if payload.billBalanceMinor < 0:
            raise HTTPException(400,"bill balance cannot be negative")
    set_balance(
        payload.id,
        payload.name,
        payload.currency,
        payload.accountType,
        payload.bank,
        payload.last4,
        payload.balanceMinor,
        payload.billBalanceMinor
    )
    return {"status":"ok"}

@app.post("/api/v1/splitwise/receivables")
def create_receivable(payload:ReceivableRequest,x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    add_receivable({"id":payload.id,"description":payload.description,"amount_minor":payload.amountMinor,
                    "currency":payload.currency,"splitwise_expense_id":payload.splitwiseExpenseId})
    return {"status":"ok"}

@app.get("/api/v1/splitwise/manual-total")
def get_manual_splitwise_total_api(currency:str="INR",x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    value=get_manual_splitwise_total(currency)
    return {"currency":currency,"amountMinor":0 if value is None else value}

@app.put("/api/v1/splitwise/manual-total")
def update_manual_splitwise_total(payload:ManualSplitwiseTotalRequest,x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    set_manual_splitwise_total(payload.currency, payload.amountMinor)
    return {"status":"ok","currency":payload.currency,"amountMinor":payload.amountMinor}

@app.get("/api/v1/splitwise/changes")
def splitwise_changes(currency:str="INR",x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    return splitwise_changes_since_reset(currency)

@app.get("/api/v1/splitwise/receivables")
def get_receivables(currency:str="INR",x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    with connection() as conn:
        rows=conn.execute(
            """SELECT id,description,amount_minor,currency,splitwise_expense_id,status,created_at
               FROM splitwise_receivables
               WHERE status='OPEN' AND currency=?
               ORDER BY created_at DESC""",
            (currency,)
        ).fetchall()
    return {"receivables":[dict(row) for row in rows]}

@app.get("/api/v1/summary")
def summary(currency:str="INR",x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return true_available(currency)

class ExpenseAddRequest(BaseModel):
    transactionIds:list[str]; description:str=""; groupId:Optional[str]=None; payerId:str; borrowed:bool=False

class ExpensePart(BaseModel):
    description:str=""; groupId:Optional[str]=None; payerId:str; amountMinor:int

class ExpenseSplitRequest(BaseModel):
    transactionId:str; parts:list[ExpensePart]

class ExpenseSplitManyRequest(BaseModel):
    transactionIds:list[str]; parts:list[ExpensePart]

class ExpenseLinkedRequest(BaseModel):
    ids:list[str]

class ExpenseGroupCountedRequest(BaseModel):
    groupId:str; counted:bool

class CardPairRequest(BaseModel):
    debitId:str; creditId:str

class ExpenseRefRequest(BaseModel):
    transactionId:str; handled:bool=True

def _expense_call(fn,*args,**kwargs):
    try:
        return fn(*args,**kwargs)
    except ExpenseError as e:
        # 503 = the Expense app is unreachable right now, so the phone should try again later;
        # 422 = a wrong choice (missing group, credit row, ...) that retrying cannot fix.
        raise HTTPException(status_code=503 if e.transient else 422,detail=str(e))

@app.get("/api/v1/splits/options")  # old name, kept for the previous app build
@app.get("/api/v1/expense/options")
def expense_options_api(x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return _expense_call(expense_options)

@app.get("/api/v1/diagnostics/recent", response_class=HTMLResponse)
def diagnostics_recent(token:str="",limit:int=30):
    """Read-only look at the newest transactions (for a phone browser, so the token comes in the address)."""
    require_token(token)
    from .diagnostics import page
    return page(max(1,min(limit,100)))

@app.get("/api/v1/diagnostics/recent.txt", response_class=PlainTextResponse)
def diagnostics_recent_text(limit:int=25,x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    from .diagnostics import text
    return text(max(1,min(limit,60)))

@app.get("/api/v1/expense/missing")
def expense_missing_api(x_sync_token:str=Header(default="")):
    """Ids of the transactions (since the start date) that are not in Expense yet: the phone draws a dot on them."""
    require_token(x_sync_token); return expense_missing_ids()

@app.get("/api/v1/expense/auto-added")
def expense_auto_added_api(after:int=0,x_sync_token:str=Header(default="")):
    """Tickets the server put into the friend's group by itself since `after` (ms); the phone shows a notification."""
    require_token(x_sync_token); return _expense_call(expense_auto_added,after)

@app.post("/api/v1/expense/linked")
def expense_linked_api(payload:ExpenseLinkedRequest,x_sync_token:str=Header(default="")):
    """Which of these transactions are already in Expense (the phone uses it to say Update instead of Add)."""
    require_token(x_sync_token)
    return {"linked":expense_linked_ids(payload.ids[:200])}

@app.get("/api/v1/expense/balances")
def expense_balances_api(x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return _expense_call(expense_balances)

@app.post("/api/v1/expense/balances/refresh")
def expense_balances_refresh_api(x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return _expense_call(expense_refresh_balances)

@app.post("/api/v1/expense/groups/counted")
def expense_group_counted_api(payload:ExpenseGroupCountedRequest,x_sync_token:str=Header(default="")):
    """Switch one Expense group on or off for the Splitwise total (the tick boxes in the Splitwise sheet)."""
    require_token(x_sync_token); return _expense_call(expense_set_group_counted,payload.groupId,payload.counted)

@app.get("/api/v1/splits/link")  # old name, kept for the previous app build
@app.get("/api/v1/expense/link")
def expense_link_api(transactionId:str,x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return expense_link_info(transactionId)

@app.post("/api/v1/splits/add")  # old name, kept for the previous app build
@app.post("/api/v1/expense/add")
def expense_add_api(payload:ExpenseAddRequest,x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    return _expense_call(expense_add_expense,payload.transactionIds,payload.description,payload.groupId,payload.payerId,borrowed=payload.borrowed)

@app.post("/api/v1/expense/split")
def expense_split_api(payload:ExpenseSplitRequest,x_sync_token:str=Header(default="")):
    """One transaction written to Expense as several expenses (parts), each with its own group, payer and amount."""
    require_token(x_sync_token)
    return _expense_call(expense_split_expense,payload.transactionId,[p.model_dump() for p in payload.parts])

@app.post("/api/v1/expense/split-many")
def expense_split_many_api(payload:ExpenseSplitManyRequest,x_sync_token:str=Header(default="")):
    """The total of several spends written to Expense as several expenses (parts) in different groups."""
    require_token(x_sync_token)
    return _expense_call(expense_split_many,payload.transactionIds,[p.model_dump() for p in payload.parts])

@app.post("/api/v1/splits/remove")  # old name, kept for the previous app build
@app.post("/api/v1/expense/remove")
def expense_remove_api(payload:ExpenseRefRequest,x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return _expense_call(expense_remove_expense,payload.transactionId)

@app.post("/api/v1/splits/handled")  # old name, kept for the previous app build
@app.post("/api/v1/expense/handled")
def expense_handled_api(payload:ExpenseRefRequest,x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return _expense_call(expense_mark_handled,payload.transactionId,payload.handled)

@app.post("/api/v1/expense/card-pair")
def expense_card_pair_api(payload:CardPairRequest,x_sync_token:str=Header(default="")):
    """The user says this bank debit and this card credit are one payment of the card bill."""
    require_token(x_sync_token); return _expense_call(expense_pair_card_payment,payload.debitId,payload.creditId)

@app.post("/api/v1/expense/card-unpair")
def expense_card_unpair_api(payload:ExpenseRefRequest,x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return _expense_call(expense_unpair_card_payment,payload.transactionId)

@app.get("/api/v1/expense/card-pairs")
def expense_card_pairs_api(x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return expense_card_payment_pairs()

@app.get("/api/v1/splits/check")  # old name, kept for the previous app build
@app.get("/api/v1/expense/check")
def expense_check_api(currency:str="INR",x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return expense_check(currency)

@app.get("/api/v1/audit")
def audit(recent:int=25,x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    result=ledger_audit(recent)
    result["expenseCheck"]=expense_check("INR")
    return result

@app.get("/api/v1/transactions")
def transactions(limit:int=100,x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return {"transactions":list_transactions(max(1,min(limit,1000)))}

@app.get("/api/v1/foreign-amounts")
def foreign_amounts(x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return {"items":foreign_amount_map()}

@app.get("/api/v1/transactions/{transaction_id}/fx")
def transaction_fx(transaction_id:str,x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return foreign_amount_info(transaction_id)

class InrAmountRequest(BaseModel):
    amountMinor:int

@app.put("/api/v1/transactions/{transaction_id}/inr-amount")
def transaction_inr_amount(transaction_id:str,req:InrAmountRequest,x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    result=set_foreign_inr_amount(transaction_id,req.amountMinor)
    if result["status"]=="NOT_FOUND": raise HTTPException(status_code=404,detail=result)
    if result["status"] in ("NOT_FOREIGN","INVALID_AMOUNT"): raise HTTPException(status_code=400,detail=result)
    return result

class SplitwiseShareRequest(BaseModel):
    shareMinor:int

@app.get("/api/v1/transactions/{transaction_id}/splitwise-share")
def transaction_splitwise_share(transaction_id:str,x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    result=splitwise_share_info(transaction_id)
    if result["status"]=="NOT_FOUND": raise HTTPException(status_code=404,detail=result)
    if result["status"]=="NOT_SALARY": raise HTTPException(status_code=400,detail=result)
    return result

@app.put("/api/v1/transactions/{transaction_id}/splitwise-share")
def set_transaction_splitwise_share(transaction_id:str,req:SplitwiseShareRequest,x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    result=set_splitwise_share(transaction_id,req.shareMinor)
    if result["status"]=="NOT_FOUND": raise HTTPException(status_code=404,detail=result)
    if result["status"] in ("NOT_SALARY","INVALID_AMOUNT"): raise HTTPException(status_code=400,detail=result)
    return result

@app.get("/api/v1/reviews")
def reviews(x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return {"reviews":list_review_queue()}

@app.get("/api/v1/transfers")
def transfers(x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return {"transfers":list_transfers()}

@app.post("/api/v1/reconcile")
def reconcile(x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    result = reconcile_all()
    rebuild_manual_splitwise_total()
    return result

@app.post("/api/v1/splitwise/rules")
def save_rule(payload:RuleRequest,x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    upsert_splitwise_rule({"id":payload.id,"merchant_pattern":payload.merchantPattern,"group_id":payload.groupId,
                           "split_mode":payload.splitMode,"user_shares_json":payload.userSharesJson,"enabled":payload.enabled})
    return {"status":"ok"}

@app.get("/api/v1/splitwise/rules")
def rules(x_sync_token:str=Header(default="")):
    require_token(x_sync_token); return {"rules":list_splitwise_rules()}

@app.get("/api/v1/splitwise/status")
def splitwise_status(x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    if not splitwise_enabled(): return {"enabled":False}
    return {"enabled":True,"user":splitwise_user()}

@app.get("/api/v1/gmail/auth-url")
def gmail_auth(x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    if os.getenv("GMAIL_ENABLED", "false").lower() != "true":
        raise HTTPException(403, "Gmail is disabled")
    try: return {"authorizationUrl":gmail_auth_url()}
    except Exception as exc: raise HTTPException(400,str(exc))

@app.get("/api/v1/gmail/callback")
def gmail_callback(code:str="",state:str="",error:str="",x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    if os.getenv("GMAIL_ENABLED", "false").lower() != "true":
        raise HTTPException(403, "Gmail is disabled")
    if error: raise HTTPException(400,error)
    try:
        gmail_finish(str(os.environ.get("GMAIL_REDIRECT_URI","")) + "?code=" + code + "&state=" + state)
        return {"status":"authorized"}
    except Exception as exc: raise HTTPException(400,str(exc))

@app.post("/api/v1/gmail/sync")
def gmail_sync_now(
    query:Optional[str]=None,
    historical:bool=False,
    fast:bool=False,
    x_sync_token:str=Header(default="")
):
    require_token(x_sync_token)
    if os.getenv("GMAIL_ENABLED", "false").lower() != "true":
        raise HTTPException(403, "Gmail is disabled")
    try:
        result = gmail_sync(query, historical=historical, fast=fast)
        rebuild_manual_splitwise_total()
        return result
    except Exception as exc: raise HTTPException(400,str(exc))

@app.post("/api/v1/splitwise/sync")
def sync_splitwise(x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    if not splitwise_enabled(): raise HTTPException(400,"Splitwise is not enabled")
    try: return {"receivables":sync_receivables()}
    except Exception as exc: raise HTTPException(400,str(exc))

@app.get("/api/v1/splitwise/groups")
def get_splitwise_groups(x_sync_token:str=Header(default="")):
    require_token(x_sync_token)
    if not splitwise_enabled(): raise HTTPException(400,"Splitwise is not enabled")
    return splitwise_groups()
