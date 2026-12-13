"""Gmail tests: parsing."""
import gmail_test_support  # noqa: F401  (sets up the shared test database)
from app.db import connection
from app.gmail_sync import parse_bank_email, _gmail_default_category, _repair_self_transfer_gmail_merchants
from app.ledger import sync_transaction
from gmail_test_support import FakeService, _message


def test_gmail_parser_supports_card_and_supported_banks():
    message = _message(
        "parser-1",
        "ICICI Bank Card ending 1012: INR 12,345.67 spent on merchant.",
        subject="ICICI Card Transaction Alert"
    )
    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, evidence = parsed
    assert transaction.amountMinor == 1234567
    assert transaction.type == "DEBIT"
    assert transaction.bank == "ICICI"
    assert transaction.accountType == "CREDIT_CARD"
    assert transaction.accountLast4 == "1012"
    assert evidence.sourceType == "GMAIL"


def test_gmail_parser_rejects_promotional_annual_fee_email():
    message = _message(
        "promo-annual-fee",
        "Dear Customer, enjoy an Annual Fee waiver for Axis Bank ACE Credit Card "
        "XX1175 on annual spends of INR 200000 by 31-07-27. Visit https://axis.example for details.",
        subject="Axis Bank Credit Card Offer",
    )
    assert parse_bank_email(message) is None


def test_gmail_parser_rejects_failed_transaction_email():
    message = _message(
        "failed-1",
        "HDFC Bank A/c XX9591 transaction of INR 500.00 failed due to network timeout.",
        subject="HDFC Bank Transaction Alert",
    )
    assert parse_bank_email(message) is None


def test_gmail_parser_rejects_future_payment_email():
    message = _message(
        "future-1",
        "HDFC Bank A/c XX9591 INR 500.00 will be debited on 10-Oct-2026.",
        subject="HDFC Bank Payment Notification",
    )
    assert parse_bank_email(message) is None


def test_gmail_parser_rejects_hdfc_bank_debit_without_reference_or_counterparty():
    message = _message(
        "hdfc-no-identity",
        "Rs.3510.00 is debited from your HDFC Bank A/c *9591. "
        "Payment successful. Your available balance is Rs.48000.00.",
        subject="HDFC Bank Transaction Alert",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "HDFC Bank Transaction Alert"},
        {"name": "From", "value": "alerts@hdfcbank.net"},
    ]

    assert parse_bank_email(message) is None


def test_gmail_parser_rejects_content_without_account_identity():
    message = _message(
        "noise-1",
        "Today: INR 55.00 spent on your card. Learn more in the references-center.",
        subject="Generic Card Newsletter",
    )

    assert parse_bank_email(message) is None


def test_gmail_parser_rejects_non_transaction_reference_text():
    message = _message(
        "noise-2",
        "HDFC Bank A/c XX9591. INR 5.00. Visit references-center for formatting.",
        subject="HDFC Account Information",
    )

    assert parse_bank_email(message) is None


def test_gmail_parser_extracts_numeric_reference_only():
    message = _message(
        "ref-1",
        "HDFC Bank A/c XX9591 debited INR 5.00. Ref UPI-12345.",
    )

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, _ = parsed
    assert transaction.reference == "UPI-12345"


def test_axis_bank_credit_email_is_parsed_from_trusted_sender():
    message = _message(
        "axis-credit-1",
        "Your A/c XX1234 has been credited with INR 1.00. "
        "Transaction reference: 123456789.",
        subject="Axis Bank Credit Alert",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "Axis Bank Credit Alert"},
        {"name": "From", "value": "alerts@axisbank.com"},
    ]

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, evidence = parsed
    assert transaction.amountMinor == 100
    assert transaction.type == "CREDIT"
    assert transaction.bank == "AXIS"
    assert transaction.accountType == "BANK_ACCOUNT"
    assert transaction.accountLast4 == "1234"
    assert evidence.direction == "CREDIT"


def test_axis_credit_with_available_balance_is_not_rejected():
    message = _message(
        "axis-credit-balance",
        "Your A/c XX1234 has been credited with INR 1.00. "
        "Transaction reference: 987654321. Available balance is INR 101.00.",
        subject="Axis Bank Credit Alert",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "Axis Bank Credit Alert"},
        {"name": "From", "value": "alerts@axisbank.com"},
    ]

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, _ = parsed
    assert transaction.amountMinor == 100
    assert transaction.type == "CREDIT"
    assert transaction.bank == "AXIS"


def test_axis_real_bank_in_sender_and_html_style_credit_alert():
    message = _message(
        "axis-real-format",
        "01-10-2026 Dear Customer, Here's the summary of your transaction: "
        "Amount Credited: INR 1.00 Account Number: XX3370 "
        "Date & Time: 01-10-26, 17:15:42 IST "
        "Transaction Info: UPI/P2A/18335801167/ABDUL WAS/HDFC/Paym",
        subject="INR 1.00 was credited to your A/c.",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "INR 1.00 was credited to your A/c."},
        {"name": "From", "value": "Axis Bank Alerts <alerts@axis.bank.in>"},
    ]

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, _ = parsed
    assert transaction.amountMinor == 100
    assert transaction.type == "CREDIT"
    assert transaction.bank == "AXIS"
    assert transaction.accountLast4 == "3370"
    assert transaction.reference == "18335801167"
    assert transaction.accountType == "BANK_ACCOUNT"


def test_axis_account_alert_takes_priority_over_card_footer_text():
    message = _message(
        "axis-account-priority",
        "Here's the summary of your transaction: "
        "Amount Credited: INR 5.00 Account Number: XX3370. "
        "Never share your OTP or CVV. Apply Now for a credit card.",
        subject="INR 5.00 was credited to your A/c.",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "INR 5.00 was credited to your A/c."},
        {"name": "From", "value": "Axis Bank Alerts <alerts@axis.bank.in>"},
    ]

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, _ = parsed
    assert transaction.bank == "AXIS"
    assert transaction.type == "CREDIT"
    assert transaction.accountType == "BANK_ACCOUNT"
    assert transaction.accountLast4 == "3370"


def test_icici_real_credit_card_alert_from_bank_in_sender():
    message = _message(
        "icici-real-format",
        "Dear Customer, Your ICICI Bank Credit Card XX1012 has been used "
        "for a transaction of INR 548.00 on Oct 01, 2026 at 06:05:28. "
        "Info: AMAZON PAY IN RECHARGE. "
        "The Available Credit Limit on your card is INR 346849.06 and Total Credit Limit is INR 380000.00. "
        "You can pay your Credit Card bills from your bank account.",
        subject="Transaction alert for your ICICI Bank Credit Card",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "Transaction alert for your ICICI Bank Credit Card"},
        {"name": "From", "value": "credit_cards@icici.bank.in"},
    ]

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, evidence = parsed
    assert transaction.amountMinor == 54800
    assert transaction.type == "DEBIT"
    assert transaction.bank == "ICICI"
    assert transaction.accountType == "CREDIT_CARD"
    assert transaction.paymentMethod == "CARD"
    assert transaction.accountLast4 == "1012"
    assert transaction.merchantOrPayee == "AMAZON PAY IN RECHARGE"
    assert transaction.reference is None
    assert evidence.reference is None


def test_axis_self_transfer_merchant_can_use_matching_hdfc_entry():
    axis_message = _message(
        "imap:[Gmail]/All Mail:11:99005",
        "Dear Abdul Wasiq, Here's the summary of your transaction. "
        "Amount Credited: INR 6.00 Account Number: XX3370 "
        "Transaction Info: UPI/P2A/930624306800/ABDUL WAS/HDFC/Paym",
        subject="INR 6.00 was credited to your A/c.",
        internal_date="1790805600000",
    )
    axis_message["payload"]["headers"] = [
        {"name": "Subject", "value": "INR 6.00 was credited to your A/c."},
        {"name": "From", "value": "Axis Bank Alerts <alerts@axis.bank.in>"},
    ]
    parsed = parse_bank_email(axis_message)
    assert parsed is not None
    axis_tx, _ = parsed

    class Hdfc:
        id = "sms-hdfc-self-transfer"
        amountMinor = 600
        currency = "INR"
        type = "DEBIT"
        paymentMethod = "UPI"
        accountType = "BANK_ACCOUNT"
        bank = "HDFC"
        merchantOrPayee = "ABDUL WASIQ"
        accountLast4 = "9591"
        reference = "930624306800"
        timestamp = 1790805595000
        category = "TRANSFER"
        confidence = 1.0

    sync_transaction(Hdfc())

    with connection() as conn:
        conn.execute(
            """
            INSERT INTO transactions
            (id,amount_minor,currency,type,payment_method,account_type,bank,
             merchant_or_payee,account_last4,reference,timestamp,category,
             confidence,duplicate_of,status,created_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,
            (
                axis_tx.id, 600, "INR", "CREDIT", "UPI", "BANK_ACCOUNT",
                "AXIS", None, "3370", axis_tx.reference,
                1790805600000, "OTHER", 1.0, None, "ACTIVE", 1790805600000
            ),
        )
        conn.execute(
            """
            INSERT INTO gmail_messages
            (id,thread_id,internal_date,sender,subject,fingerprint,status,created_at)
            VALUES (?,?,?,?,?,?,?,?)
            """,
            (
                "11:99005", "thread-axis-self-transfer", 1790805600000,
                "alerts@axis.bank.in", "INR 6.00 was credited to your A/c.",
                "axis-self-transfer-fingerprint", "PARSED", 1790805600000
            ),
        )
        conn.execute(
            """
            INSERT INTO evidence
            (id,source_type,source_id,status,observed_at,transaction_id,
             matched_transaction_id,amount_minor,currency,direction,
             bank_provider,account_last4,reference,content_hash,confidence,created_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,
            (
                "gmail-evidence:" + axis_message["id"], "GMAIL",
                axis_message["id"], "UNMATCHED", 1790805600000, axis_tx.id,
                None, 600, "INR", "CREDIT", "AXIS", "3370",
                axis_tx.reference, "axis-self-transfer-hash", 1.0,
                1790805600000
            ),
        )

    assert _repair_self_transfer_gmail_merchants(FakeService([axis_message])) == 1
    assert _repair_self_transfer_gmail_merchants(FakeService([axis_message])) == 0

    with connection() as conn:
        row = conn.execute(
            "SELECT merchant_or_payee FROM transactions WHERE id=?",
            (axis_tx.id,),
        ).fetchone()

    assert row["merchant_or_payee"] == "ABDUL WASIQ"


def test_axis_transaction_info_reference_is_normalized_to_rrn():
    message = _message(
        "axis-reference-normalized",
        "Dear Customer, Here's the summary of your transaction. "
        "Amount Credited: INR 4.00 Account Number: XX3370 "
        "Transaction Info: UPI/P2A/739593577194/ABDUL WAS/HDFC/Paym",
        subject="INR 4.00 was credited to your A/c.",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "INR 4.00 was credited to your A/c."},
        {"name": "From", "value": "Axis Bank Alerts <alerts@axis.bank.in>"},
    ]

    parsed = parse_bank_email(message)
    assert parsed is not None
    transaction, evidence = parsed
    assert transaction.reference == "739593577194"
    assert evidence.reference == "739593577194"


def test_axis_transaction_info_is_not_merchant():
    message = _message(
        "axis-no-merchant",
        "Dear Customer, Here's the summary of your transaction: "
        "Amount Debited: INR 6.00 Account Number: XX3370 "
        "Date & Time: 30-09-26, 23:54:16 IST "
        "Transaction Info: UPI/P2A/361639089310/ABDUL WASIQ "
        "If this transaction was not initiated by you: To block UPI: SMS BLOCKUPI.",
        subject="INR 6.00 was debited from your A/c.",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "INR 6.00 was debited from your A/c."},
        {"name": "From", "value": "Axis Bank Alerts <alerts@axis.bank.in>"},
    ]

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, _ = parsed
    assert transaction.bank == "AXIS"
    assert transaction.accountType == "BANK_ACCOUNT"
    assert transaction.reference == "361639089310"
    assert transaction.merchantOrPayee == "ABDUL WASIQ"


def test_icici_transaction_subject_is_not_a_reference():
    message = _message(
        "icici-no-fake-ref",
        "Your ICICI Bank Credit Card XX1012 has been used for a transaction "
        "of INR 641.00. Info: AMAZON PAY GROCERY. "
        "The Available Credit Limit on your card is INR 100000.00.",
        subject="Transaction alert for your ICICI Bank Credit Card",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "Transaction alert for your ICICI Bank Credit Card"},
        {"name": "From", "value": "credit_cards@icici.bank.in"},
    ]

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, _ = parsed
    assert transaction.reference is None
    assert transaction.merchantOrPayee == "AMAZON PAY GROCERY"


def test_axis_credit_direction_ignores_footer_debit_words():
    message = _message(
        "axis-credit-footer-direction",
        "Dear Customer, Here's the summary of your transaction. "
        "Amount Credited: INR 6.00 Account Number: XX3370 "
        "Date & Time: 03-10-26, 15:23:16 IST "
        "Transaction Info: UPI/P2A/930624306800/ABDUL WAS/HDFC/Paym "
        "Payment successful. You may be charged for card services. "
        "Do not share your credit card or debit details.",
        subject="INR 6.00 was credited to your A/c.",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "INR 6.00 was credited to your A/c."},
        {"name": "From", "value": "Axis Bank Alerts <alerts@axis.bank.in>"},
    ]

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, evidence = parsed
    assert transaction.amountMinor == 600
    assert transaction.type == "CREDIT"
    assert transaction.paymentMethod == "UPI"
    assert transaction.accountType == "BANK_ACCOUNT"
    assert transaction.bank == "AXIS"
    assert transaction.accountLast4 == "3370"
    assert transaction.reference == "930624306800"
    assert evidence.direction == "CREDIT"


def test_gmail_axis_credit_gets_transfer_category():
    message = _message(
        "axis-credit-category",
        "Amount Credited: INR 4.00\\n"
        "Account Number: XX3370\\n"
        "Date & Time: 03-10-26, 14:05:03 IST\\n"
        "Transaction Info: UPI/P2A/739593577194/ABDUL WAS/HDFC/Paym...",
        subject="INR 4.00 was credited to your A/c.",
    )
    message["payload"]["headers"][1]["value"] = "Axis Bank Alerts <alerts@axis.bank.in>"

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, _ = parsed
    assert transaction.type == "CREDIT"
    assert transaction.bank == "AXIS"
    assert transaction.accountLast4 == "3370"
    assert transaction.reference == "739593577194"
    assert transaction.category == "TRANSFER"


def test_gmail_credit_category_specific_cases():
    assert _gmail_default_category("CREDIT", "refund for UPI transaction") == "REFUND"
    assert _gmail_default_category("CREDIT", "monthly salary credited") == "SALARY"
    assert _gmail_default_category("CREDIT", "amount credited via UPI") == "TRANSFER"


def test_foreign_currency_card_email_uses_the_spend_not_the_available_limit():
    message = _message(
        "usd-1",
        "Dear Customer, Your ICICI Bank Credit Card XX1012 has been used "
        "for a transaction of USD 205.70 on Oct 21, 2026 at 22:19:26. "
        "Info: UZAIRWAYS. "
        "The Available Credit Limit on your card is INR 61312.07 and Total Credit Limit is INR 200000.00. "
        "You can pay your Credit Card bills from your bank account.",
        subject="Transaction alert for your ICICI Bank Credit Card",
        internal_date="1790491657000",
    )
    parsed = parse_bank_email(message)
    assert parsed is not None
    transaction, evidence = parsed
    assert transaction.amountMinor == 20570
    assert transaction.currency == "USD"
    assert evidence.currency == "USD"


def test_axis_card_received_your_payment_email_is_card_credit():
    message = _message(
        "axis-card-payment",
        "Dear Customer, we have received your payment of INR 33,136.06 on your "
        "Axis Bank Credit Card no. XX9206. Available Limit: INR 129893.14.",
        subject="Axis Bank Alerts",
        internal_date="1792000000000",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "Axis Bank Alerts"},
        {"name": "From", "value": "Axis Bank Alerts <alerts@axis.bank.in>"},
    ]

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, _ = parsed
    assert transaction.amountMinor == 3313606
    assert transaction.type == "CREDIT"
    assert transaction.accountType == "CREDIT_CARD"
    assert transaction.accountLast4 == "9206"
    assert transaction.category == "TRANSFER"


def test_axis_credit_card_spend_email_is_debit():
    message = _message(
        "axis-card-spend",
        "Dear Abdul Wasiq, Here's the summary of your Axis Bank Credit Card Transaction: "
        "Transaction Amount: INR 100 spent on credit card no. XX9206. "
        "Available Limit: INR 129893.14.",
        subject="Axis Bank Alerts",
        internal_date="1790951871000",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "Axis Bank Alerts"},
        {"name": "From", "value": "Axis Bank Alerts <alerts@axis.bank.in>"},
    ]

    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, evidence = parsed
    assert transaction.amountMinor == 10000
    assert transaction.type == "DEBIT"
    assert transaction.bank == "AXIS"
    assert transaction.accountType == "CREDIT_CARD"
    assert transaction.accountLast4 == "9206"
    assert evidence.direction == "DEBIT"


def test_icici_statement_email_with_styled_html_and_masked_card_is_a_card_bill():
    from app.gmail_parsing import parse_card_bill_email

    style = 'style="font-family:Roboto,Arial;font-size:16px;color:#ffffff;padding:8px 0;margin:0;line-height:24px"'
    html = (
        "<style>.a{color:red}</style>"
        f"<div {style}><span {style}>ICICI Bank Credit Card</span><span {style}>XX1012</span></div>"
        f"<p {style}>Minimum Amount Due: &#8377;110.00</p>"
        f"<p {style}>Total Amount Due:</p><p {style}><b {style}>&#8377;2,088.00</b></p>"
    )
    message = _message(
        "icici-bill-1",
        html,
        subject="Amazon Pay ICICI Bank Credit Card Statement for the period September 29, 2026 to October 28, 2026",
    )
    message["payload"]["headers"] = [
        {"name": "Subject", "value": message["payload"]["headers"][0]["value"]},
        {"name": "From", "value": "ICICI Bank <credit_cards@icici.bank.in>"},
    ]

    bill = parse_card_bill_email(message)

    assert bill is not None
    assert bill["amountMinor"] == 208800  # the total, not the 110.00 minimum
    assert bill["bank"] == "ICICI"
    assert bill["accountLast4"] == "1012"


def test_statement_email_without_a_card_number_is_not_guessed():
    from app.gmail_parsing import parse_card_bill_email

    message = _message("no-card", "Your statement is ready. Total Amount Due: Rs. 2,088.00",
                       subject="Your credit card statement")
    assert parse_card_bill_email(message) is None


def _axis_statement_email(total, subject):
    html = (
        "<p>Dear Customer,</p><p>Please find enclosed your credit card statement for NOVEMBER 2026.</p>"
        "<table><tr><th>Total Amount Due INR</th><th>Minimum Amount Due (INR)</th>"
        "<th>Payment Due Date (DD-MM-YYYY)</th></tr>"
        f"<tr><td>{total}</td><td>889 Dr</td><td>21/11/2026</td></tr></table>"
    )
    message = _message("axis-stmt", html, subject=subject)
    message["payload"]["headers"][1]["value"] = "cc.statements@axis.bank.in"
    return message


def test_axis_statement_table_layout_is_a_card_bill():
    from app.gmail_parsing import parse_card_bill_email

    bill = parse_card_bill_email(_axis_statement_email(
        "44445.93 Dr", "Airtel Axis Bank Rupay Credit Card ending XX06 - November 2026"))
    assert bill["amountMinor"] == 4444593
    assert bill["bank"] == "AXIS"
    assert bill["accountLast2"] == "06"

    bill = parse_card_bill_email(_axis_statement_email(
        "179761.31 Dr", "Your Axis Bank Ace Credit Card Statement ending XX75 - November 2026"))
    assert bill["amountMinor"] == 17976131
    assert bill["accountLast2"] == "75"


def test_axis_statement_with_a_credit_balance_is_not_a_bill():
    from app.gmail_parsing import parse_card_bill_email

    assert parse_card_bill_email(_axis_statement_email(
        "120.00 Cr", "Axis Bank Ace Credit Card Statement ending XX75")) is None


def test_fully_masked_card_number_identifies_an_sbi_statement():
    from app.gmail_parsing import parse_card_bill_email

    message = _message(
        "sbi-stmt",
        "<p>Statement for card XXXX XXXX XXXX 0065</p><p>Total Amount Due: Rs. 1,770.00</p>",
        subject="Your BPCL SBI Card OCTANE Monthly Statement -Nov 2026",
    )
    message["payload"]["headers"][1]["value"] = "Statements@sbicard.com"
    bill = parse_card_bill_email(message)
    assert bill["amountMinor"] == 177000
    assert bill["bank"] == "SBI"
    assert bill["accountLast4"] == "0065"


def test_axis_statement_table_total_wins_over_a_later_rupee_figure():
    from app.gmail_parsing import parse_card_bill_email

    # Same table, followed by prose that mentions a fee in rupees.
    extra = _message("axis-fee", (
        "<table><tr><th>Total Amount Due INR</th><th>Minimum Amount Due (INR)</th></tr>"
        "<tr><td>44445.93 Dr</td><td>889 Dr</td></tr></table>"
        "<p>A late payment fee of Rs. 1500 applies after the due date.</p>"),
        subject="Airtel Axis Bank Rupay Credit Card ending XX06 - November 2026")
    extra["payload"]["headers"][1]["value"] = "cc.statements@axis.bank.in"
    assert parse_card_bill_email(extra)["amountMinor"] == 4444593


def test_sbi_card_sender_is_a_known_bank_and_not_skipped():
    from app.gmail_parsing import _recognized_bank
    from app.gmail_sync import _is_unlikely_bank_mail

    assert _recognized_bank("Your statement", "statements@sbicard.com") == "SBI"
    stats = {"ignoredCount": 0, "notes": []}
    item = {"from": "SBI Card <statements@sbicard.com>", "subject": "Your SBI Card Monthly Statement"}
    assert _is_unlikely_bank_mail(item, stats) is False
    assert stats["ignoredCount"] == 0


def test_sbi_card_statement_email_with_plain_table_and_masked_card():
    from app.gmail_parsing import parse_card_bill_email

    html = (
        "<p>Dear Cardholder</p><p>Attached herewith is the monthly statement of your SBI Credit Card "
        "ending with XXXX XXXX XXXX XX65. Please note that your statement is password protected.</p>"
        "<table><tr><td>Total amount due (&#8377;)</td><td>Minimum amount due (&#8377;)</td>"
        "<td>Payment due date</td></tr>"
        "<tr><td>1,770.00</td><td>200.00</td><td>21-Nov-2026</td></tr></table>"
    )
    message = _message("sbi-stmt", html, subject="Your BPCL SBI Card OCTANE Monthly Statement -Nov 2026")
    message["payload"]["headers"][1]["value"] = "Statements@sbicard.com"
    bill = parse_card_bill_email(message)
    assert bill["amountMinor"] == 177000
    assert bill["bank"] == "SBI"
    assert bill["accountLast2"] == "65"


def test_icici_8001_statement_email_reads_total_and_full_card():
    from app.gmail_parsing import parse_card_bill_email

    html = (
        "<h1>Credit Card Statement</h1><p>Payment due</p><p>by November 20, 2026</p>"
        "<div><span>ICICI Bank Credit Card</span><span>XX8001</span></div>"
        "<p>Minimum Amount Due: &#8377;3,064.49</p>"
        "<p>Total Amount Due:</p><p><b>&#8377;3,064.49</b></p>"
    )
    message = _message("icici-8001", html, subject="Your ICICI Bank Credit Card Statement for the period")
    message["payload"]["headers"] = [
        {"name": "Subject", "value": "Your ICICI Bank Credit Card Statement for the period"},
        {"name": "From", "value": "ICICI Bank <credit_cards@icici.bank.in>"},
    ]
    bill = parse_card_bill_email(message)
    assert bill["amountMinor"] == 306449
    assert bill["bank"] == "ICICI"
    assert bill["accountLast4"] == "8001"


INDUSIND_ALERT_BODY = (
    "The transaction on your IndusInd Bank Credit Card ending 3526 for INR 47,508.00 on 29-11-2026 02:50:44 pm "
    "at Cleartrip Private L is Approved. Available Limit: INR 12,492.06.\n\n"
    "In case you have not authorized this transaction, you can block your Credit Card instantly by sending SMS "
    "BLOCK 3526 to 5676757 from your registered mobile number. Please call 18602677777 for further queries.\n\n"
    "Warm regards, IndusInd Bank\nTake Full Control of your Credit Card with IndusInd Bank Mobile Banking App - "
    "INDIE Download Now. Redeem Reward Points and avail offers on www.indusmoments.com Visit Now. Convert to EMI* "
    "Convert your transactions to EMI now with IndusInd Bank Mobile Banking App - INDIE Convert Now.\n"
    "This is an auto generated email, please do not reply to this email.\nT&C Apply*: EMI conversion is subject "
    "to eligibility."
)


def _indusind_message(message_id, body=INDUSIND_ALERT_BODY):
    message = _message(message_id, body, subject="Transaction Alert - IndusInd Bank Credit Card")
    message["payload"]["headers"][1]["value"] = "IndusInd Bank <transactionalert@indusind.com>"
    return message


def test_gmail_parser_reads_the_indusind_card_transaction_alert():
    parsed = parse_bank_email(_indusind_message("indusind-1"))
    assert parsed is not None
    transaction, evidence = parsed
    assert transaction.amountMinor == 4_750_800  # the spend, not the 12,492.06 available limit
    assert transaction.type == "DEBIT"
    assert transaction.bank == "INDUSIND"
    assert transaction.accountType == "CREDIT_CARD"
    assert transaction.paymentMethod == "CARD"
    assert transaction.accountLast4 == "3526"
    assert transaction.merchantOrPayee == "Cleartrip Private L"
    assert evidence.sourceType == "GMAIL" and evidence.direction == "DEBIT"


def test_gmail_parser_ignores_indusind_alerts_that_are_not_approved_spends():
    declined = INDUSIND_ALERT_BODY.replace("is Approved", "is Declined")
    assert parse_bank_email(_indusind_message("indusind-declined", declined)) is None
    # Without the word "Approved" there is no completed spend to book.
    unknown = INDUSIND_ALERT_BODY.replace("is Approved", "is being processed")
    assert parse_bank_email(_indusind_message("indusind-unknown", unknown)) is None


def test_axis_field_layout_card_alert_is_a_spend():
    from gmail_test_support import _message, parse_bank_email

    body = (
        "Transaction amount (INR): INR 87440\nMerchant name: AKBAR ONLIN\nAxis Bank Credit Card No.: XX1175\n"
        "Date and time: 05-12-2026 02:46:59 IST\nAvailable limit (INR): 1547.15\n"
        "Total credit limit (INR): 245000\nTo convert the Transaction into EMI, Click here"
    )
    message = _message("axis-field-1", body, subject="Transaction alert on Axis Bank Credit Card")
    message["payload"]["headers"][1]["value"] = "Axis Bank <alerts@axis.bank.in>"
    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, _evidence = parsed
    assert transaction.amountMinor == 8744000
    assert transaction.type == "DEBIT"
    assert transaction.accountType == "CREDIT_CARD"
    assert transaction.bank == "AXIS"
    assert transaction.accountLast4 == "1175"
    assert transaction.merchantOrPayee == "AKBAR ONLIN"


def test_axis_field_layout_declined_alert_is_ignored():
    from gmail_test_support import _message, parse_bank_email

    body = "Transaction amount (INR): INR 500\nMerchant name: X\nAxis Bank Credit Card No.: XX1175\nTransaction declined"
    message = _message("axis-field-2", body, subject="Transaction alert on Axis Bank Credit Card")
    message["payload"]["headers"][1]["value"] = "Axis Bank <alerts@axis.bank.in>"
    assert parse_bank_email(message) is None


def test_axis_field_layout_alert_survives_emi_footer_and_html():
    from gmail_test_support import _message, parse_bank_email

    body = (
        "<p>Thank you for using your Axis Bank Credit Card.</p><table>"
        "<tr><td>Transaction amount (INR):</td><td>INR 87440</td></tr>"
        "<tr><td>Merchant name:</td><td>AKBAR ONLIN</td></tr>"
        "<tr><td>Axis Bank Credit Card No.:</td><td>XX1175</td></tr>"
        "<tr><td>Date and time:</td><td>05-12-2026 02:46:59 IST</td></tr>"
        "<tr><td>Available limit (INR):</td><td>1547.15</td></tr>"
        "<tr><td>Total credit limit (INR):</td><td>245000</td></tr></table>"
        "<p>To convert the Transaction into EMI, <a href='x'>Click here</a>. A processing fee will be charged "
        "and the EMI amount is due on your next statement. Pending approval. Do not share OTP or CVV.</p>"
    )
    message = _message("axis-field-3", body, subject="Transaction alert on Axis Bank Credit Card")
    message["payload"]["headers"][1]["value"] = "Axis Bank <alerts@axis.bank.in>"
    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, _evidence = parsed
    assert transaction.amountMinor == 8744000
    assert transaction.type == "DEBIT"
    assert transaction.merchantOrPayee == "AKBAR ONLIN"


def test_axis_field_layout_alert_amount_without_inr_prefix_or_split_cells():
    from gmail_test_support import _message, parse_bank_email

    body = (
        "<table><tr><td>Transaction&nbsp;amount (INR):</td><td><span>87440</span></td></tr>"
        "<tr><td>Merchant name:</td><td>AKBAR ONLIN</td></tr>"
        "<tr><td>Axis Bank Credit Card No.:</td><td>XX1175</td></tr>"
        "<tr><td>Available limit (INR):</td><td>1547.15</td></tr></table>"
    )
    message = _message("axis-field-4", body, subject="Transaction alert on Axis Bank Credit Card")
    message["payload"]["headers"][1]["value"] = "Axis Bank <alerts@axis.bank.in>"
    parsed = parse_bank_email(message)

    assert parsed is not None
    assert parsed[0].amountMinor == 8744000
    assert parsed[0].accountLast4 == "1175"


def test_payment_credited_to_a_loan_account_is_not_a_transaction():
    message = _message(
        "loan-credit-1",
        "Dear Customer, INR 11100.00 was credited to your Loan account no. XX8590 on 11-12-2026.",
        subject="Payment credited to your Loan account",
    )
    assert parse_bank_email(message) is None


def test_mobikwik_card_bill_paid_email_is_a_credit_on_that_card():
    message = _message(
        "mobikwik-bill-1",
        "Bill Payment Successful Hi Abdul Wasiq, Your Credit Card bill payment is now successful. Total Payment 10000.0 "
        "AXIS BANK Bill Payment on Dec 13, 2026 (Sunday) | MobiKwik Transaction Details Card Number XXXXXXXXXXXX1175 "
        "Transaction ID MBK1429651878 PAID VIA Wallet: 0.0 Payment Gateway: 10000.0",
        subject="Your AXIS BANK Credit Card bill of ₹ 10000.0 has now been paid!",
    )
    parsed = parse_bank_email(message)

    assert parsed is not None
    transaction, evidence = parsed
    assert transaction.type == "CREDIT"
    assert transaction.accountType == "CREDIT_CARD"
    assert transaction.bank == "AXIS"
    assert transaction.accountLast4 == "1175"
    assert transaction.amountMinor == 1000000
    assert "bill payment" in transaction.merchantOrPayee.lower()
    assert transaction.reference == "MBK1429651878"


def test_a_masked_card_number_names_the_card_by_its_last_four_digits():
    from app.gmail_parsing import _account_last4
    assert _account_last4("Payment received on your ICICI Bank Credit Card 4035XXXXXXXX8001 on 13-Dec-26") == "8001"
    assert _account_last4("Axis Bank Credit Card no. XX9206") == "9206"
