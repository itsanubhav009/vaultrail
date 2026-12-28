package dev.vaultrail.ledger;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** ADMIN only; SecurityConfig protects everything under /api/v1/admin. */
@RestController
class ReconciliationController {
    private final Reconciliation reconciliation;

    ReconciliationController(Reconciliation reconciliation) {
        this.reconciliation = reconciliation;
    }

    @GetMapping("/api/v1/admin/reconciliation")
    ReconciliationReport run() {
        return reconciliation.run();
    }
}
