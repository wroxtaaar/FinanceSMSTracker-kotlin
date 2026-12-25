package com.example.financesmstracker.integration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TicketNotifierTest {
    @Test
    fun theNotificationSaysAmountGroupAndCard() {
        val (title, body) = TicketNotifier.text(TicketNotifier.Added(1L, 1_250_000L, "MAKEMYTRIP", "1175"), "Aaqib")
        assertEquals("Ticket ₹12500.00 added to Aaqib", title)
        assertTrue(body.startsWith("MAKEMYTRIP · card 1175"))
    }
}
