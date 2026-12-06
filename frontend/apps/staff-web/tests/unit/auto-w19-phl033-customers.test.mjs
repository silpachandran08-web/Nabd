// PHL-033: the counter's customer chip and the prescriber directory wiring. `npm run -s test:unit`.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { worthLooking, customerProblem, needsAddress, purchaseText, CONSENT_BASES } from "../../app/(clinic)/pharmacy/pos/customerRules.ts";
import { saleBody } from "../../app/(clinic)/pharmacy/pos/posCart.ts";

const app = new URL("../../", import.meta.url).pathname;
const read = (p) => readFileSync(app + p, "utf8");
const item = (scheduleClass) => ({ id: "i", code: "C", name: "Fixture", generic: null, gtin: null, price: 10, scheduleClass, isRx: false, onHand: 5 });
const cust = (hasAddress) => ({ patientId: "p1", name: "Fixture Customer", phoneMasked: "******1234", hasAddress, lastPurchases: [] });

test("AC1: a lookup is sent only for 3+ digits or 3+ letters", () => {
  assert.equal(worthLooking("98"), false);
  assert.equal(worthLooking("+9 8"), false);
  assert.equal(worthLooking("987"), true);
  assert.equal(worthLooking("me"), false);
  assert.equal(worthLooking("mee"), true);
  assert.equal(worthLooking("  "), false);
  assert.equal(worthLooking("منى"), true);
});

test("AC1: the last purchases read as the bill number and the items", () => {
  assert.equal(purchaseText({ invoiceId: "x", invoiceNumber: "INV-000001", purchasedAt: "2026-12-01T10:00:00Z", total: 20, items: ["A", "B"] }), "INV-000001 · A, B");
});

test("AC2: a new customer needs only a name and a phone (plus the notice and a stated basis)", () => {
  const ok = { name: "A", phone: "9876543210", basis: "consent", noticeShown: true };
  assert.equal(customerProblem(ok), null);
  assert.equal(customerProblem({ ...ok, name: " " }), "needName");
  assert.equal(customerProblem({ ...ok, phone: "12" }), "needPhone");
  assert.equal(customerProblem({ ...ok, basis: "marketing" }), "needBasis");
  assert.equal(customerProblem({ ...ok, noticeShown: false }), "needNotice");
  assert.deepEqual([...CONSENT_BASES], ["consent", "contract", "legal_obligation"]);
});

test("AC2: the address is asked only when an H1 item is in the cart and the customer has none", () => {
  const h1 = [{ item: item("IN_H1"), qty: 1 }];
  const otc = [{ item: item("OTC"), qty: 1 }];
  assert.equal(needsAddress(h1, cust(false)), true);
  assert.equal(needsAddress(h1, cust(true)), false);
  assert.equal(needsAddress(otc, cust(false)), false);
  assert.equal(needsAddress(h1, null), false);
});

test("the sale carries the customer id only when one is picked", () => {
  const cart = [{ item: item("OTC"), qty: 2 }];
  assert.equal(saleBody(cart).customerId, undefined);
  assert.equal(saleBody(cart, undefined, "p1").customerId, "p1");
});

test("wiring: the chip is gated by pharmacy:dispense and held offline; the sale waits for an H1 address; the paper Rx autocomplete reads the directory", () => {
  const pos = read("app/(clinic)/pharmacy/pos/PosScreen.tsx");
  assert.match(pos, /const canCustomer = can\("pharmacy:dispense"\)/);
  assert.match(pos, /\{canCustomer && !offline && <PosCustomer/);
  assert.match(pos, /waitingAddress/);
  assert.match(pos, /saleBody\(cart, canPay \? rows : undefined, customer\?\.patientId\)/);
  assert.match(read("app/components/checkout/PaperRxDialog.tsx"), /api\.get<Prescriber\[\]>\("\/pharmacy\/prescribers"\)/);
  const comp = read("app/(clinic)/pharmacy/pos/PosCustomer.tsx");
  assert.match(comp, /noticeShown/);
  assert.match(comp, /\/pharmacy\/customers/);
});
