# FIN-021 QA fix (D1-D5), branch team/s28-e20
- D1: a held advance with a processing gateway refund is not applied at checkout or forfeited (lockHeld + refundInFlight after the row lock); webhook completion writes audit/event only when the row actually moved.
- D2: reschedule and clinic-initiated moves carry the deposit and its payment link to the new appointment id (BookingDepositPort.appointmentMoved, same tx, audit billing.deposit_moved, idempotent).
- D3: an amount too large for minor units is 422 EXCEEDS_REFUNDABLE, not 500.
- D4: edge Booking carries Core's deposit; a CONFIRMED WhatsApp reply adds the link and amount (done.deposit; hi/kn/te/ar need native review). The edge has no booking-page response.
- D5: refund id is the gateway idempotency key/receipt; only RefundRefused fails a row, other errors leave it processing (still counted); the webhook can match by receipt.
- Tests: backend 95 run, 5 failures, all allowed base-red (scratchpad e20-fix2.log); edge 67/0; CI scripts and the fin021 node test pass.
- Open: RazorpayGateway (FIN-019) is not wired to PaymentGatewayPort; a real adapter must send refundId as the receipt. No fetchRefund status check yet (shortcut comment in send()).
