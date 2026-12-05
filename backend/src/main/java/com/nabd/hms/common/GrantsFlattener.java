package com.nabd.hms.common;

import java.util.ArrayList;
import java.util.List;

/** ModuleGrant[] (as stored in roles.grants) -> ["module:action", ...] for the JWT permissions claim. */
public final class GrantsFlattener {

    private GrantsFlattener() {
    }

    public static List<String> flatten(List<ModuleGrant> grants) {
        List<String> out = new ArrayList<>();
        for (ModuleGrant g : grants) {
            if (g.view()) out.add(g.module() + ":view");
            if (g.create()) out.add(g.module() + ":create");
            if (g.edit()) out.add(g.module() + ":edit");
            if (g.delete()) out.add(g.module() + ":delete");
            if (g.approve()) out.add(g.module() + ":approve");
            if (g.refundDiscount()) out.add(g.module() + ":refundDiscount");
            // REC-043: the billing module's refund/discount flag also gates discounts at checkout.
            if (g.refundDiscount() && "billing".equals(g.module())) out.add("billing.discount");
            // PHL-010: approving on the pharmacy module also makes the holder a second signer of controlled-drug stock adjustments.
            if (g.approve() && "pharmacy".equals(g.module())) out.add("pharmacy:adjust_approve");
            // PHL-012: editing the pharmacy (the pharmacist's grant) also lets the holder work the in-house dispensing worklist.
            if (g.edit() && "pharmacy".equals(g.module())) out.add("pharmacy:dispense");
            // PHL-022: the controlled-drug registers (read, inspector export, corrections) go with the same grant.
            if (g.edit() && "pharmacy".equals(g.module())) out.add("pharmacy:register");
            // PHL-030: the owner's pharmacy reports (valuation, sales and margin, attach-rate) go with pharmacy approve, i.e. the owner.
            if (g.approve() && "pharmacy".equals(g.module())) out.add("pharmacy:report");
            // PHL-025: suppliers, reorder suggestions and draft purchase orders go with the same grant.
            if (g.edit() && "pharmacy".equals(g.module())) out.add("pharmacy:purchase");
<<<<<<< HEAD
            // PHL-028: what is owed to each supplier (bills, payments, ageing) goes with pharmacy approve, i.e. the owner.
            if (g.approve() && "pharmacy".equals(g.module())) out.add("pharmacy:payables");
=======
            // FIN-033: revenue-share rules, payout statements and their approval go with the billing module's refund/discount flag (the owner).
            if (g.refundDiscount() && "billing".equals(g.module())) out.addAll(List.of("payouts:view", "payouts:manage", "payouts:approve"));
>>>>>>> team/auto-w13-s6
            // PHL-017: the pharmacist's verification before dispensing goes with the same grant.
            if (g.edit() && "pharmacy".equals(g.module())) out.add("pharmacy:verify");
            // PHL-041: the lab's named permissions follow the lab module's flags: create = order tests (doctors), edit = collect
            // samples and enter results (the technician), approve = validate and release (the pathologist), delete = manage the
            // catalogue and QC (the lab manager).
            if ("lab".equals(g.module())) {
                if (g.create()) out.add("lab:order");
                if (g.edit()) out.addAll(List.of("lab:collect", "lab:result", "lab:register")); // PHL-057: the front desk walk-in
                if (g.approve()) out.addAll(List.of("lab:validate", "lab:release"));
                if (g.delete()) out.addAll(List.of("lab:catalogue", "lab:qc"));
            }
            if (g.export()) out.add(g.module() + ":export");
            if (g.breakGlass() && "clinical".equals(g.module())) out.add("clinical:breakGlass");
        }
        return out;
    }
}
