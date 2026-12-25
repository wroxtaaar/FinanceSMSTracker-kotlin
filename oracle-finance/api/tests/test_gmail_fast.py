from app.gmail_imap import IMAPService


class FakeImap:
    def __init__(self):
        self.calls = []

    def uid(self, command, _charset, *args):
        self.calls.append((command, args))
        if command == "SEARCH":
            return "OK", [b"7 9"]
        header = b"From: Axis <alerts@axis.bank.in>\r\nSubject: Alert\r\n\r\n"
        return "OK", [(b"1 (UID 9 BODY[HEADER.FIELDS (FROM SUBJECT)]", header), b")",
                      (b"2 (UID 7 BODY[HEADER.FIELDS (FROM SUBJECT)]", header), b")"]


def test_the_quick_scan_is_one_search_and_one_header_fetch():
    service = IMAPService.__new__(IMAPService)
    service.fast, service.uidvalidity, service.folder = True, "1", "All"
    imap = FakeImap()
    out = service._list_recent_fast(imap, 100)
    assert [c[0] for c in imap.calls] == ["SEARCH", "FETCH"]
    assert "newer_than:2d" in imap.calls[0][1][1] and "axis.bank.in" in imap.calls[0][1][1]
    assert [m["id"] for m in out["messages"]] == ["1:9", "1:7"]
    assert out["messages"][0]["subject"] == "Alert"
