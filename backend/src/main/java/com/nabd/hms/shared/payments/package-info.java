/** COM-045: what a WhatsApp package purchase needs from payments and from treatment packages, without billing and packages
 * depending on each other. Billing implements {@link com.nabd.hms.shared.payments.PackageLinkPort}; packages implements
 * {@link com.nabd.hms.shared.payments.PackageOrderSettler}. */
@org.springframework.modulith.NamedInterface("payments")
package com.nabd.hms.shared.payments;
