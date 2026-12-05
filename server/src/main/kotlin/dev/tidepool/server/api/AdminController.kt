package dev.tidepool.server.api

import dev.tidepool.server.envs.ReconcileReport
import dev.tidepool.server.envs.Reconciler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

/** Operator endpoints. Not in MVP.md §8; read by admins (and the UI later) to see drift between cluster and DB. */
@RestController
class AdminController(private val reconciler: Reconciler) {
    /** The last scheduled result, or a fresh run if there is none yet. */
    @GetMapping("/api/v1/admin/reconcile")
    fun last(): ReconcileReport = reconciler.last ?: reconciler.reconcile()

    @PostMapping("/api/v1/admin/reconcile")
    fun run(): ReconcileReport = reconciler.reconcile()
}
