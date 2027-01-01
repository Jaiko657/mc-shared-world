package com.sharedworld.core.protocol;

/**
 * Wire-format DTOs for the Shared World sync API.
 *
 * <p>Nested records here mirror the JSON exchanged with the server. Field
 * names use {@code snake_case} to match the server's serialization without
 * needing field-naming annotations.
 */
public final class Protocol {

    private Protocol() {}

    // ----- world create/list/status -----

    public record CreateWorldRequest(String display_name) {}
    public record CreateWorldResponse(String world_id, String display_name) {}

    public record WorldStatus(
            String world_id,
            String display_name,
            long   current_version,
            // sha256 of the canonical manifest JSON for the current version.
            // Empty/null when the world has no committed version yet.
            String current_manifest_hash,
            String state,
            String lease_owner_account,
            String lease_owner_display_name,
            Long   lease_expires_at,
            // DIRTY-state metadata; null in any non-DIRTY state.
            String recovery_owner_account,
            String recovery_owner_display,
            Long   recovery_started_at,
            Long   dirty_expires_at,
            // Mod-set drift detection. Hash and id list reported by the
            // most-recent commit or checkpoint. Null on worlds shared
            // before mod-set tracking was added.
            String mod_set_hash,
            java.util.List<String> mod_set
    ) {}

    /** Each row from {@code GET /api/worlds}. Fewer fields than WorldStatus — the
     *  server's list endpoint projects only what the world-list UI needs. */
    public record WorldsListItem(
            String world_id,
            String display_name,
            long   current_version,
            String current_manifest_hash,
            String state,
            String lease_owner_display_name,
            Long   lease_expires_at,
            String recovery_owner_display,
            String recovery_owner_account,
            Long   recovery_started_at,
            Long   dirty_expires_at,
            // Caller's role on this world ("owner" / "player" / null). Used
            // by the browser screen to decide whether to render an Invite
            // button on the row.
            String role,
            // Server-resolved hint: caller may issue an invite for this
            // world (true for owners and admins; also true in dev mode).
            Boolean can_invite
    ) {}

    public record WorldsListResponse(java.util.List<WorldsListItem> worlds) {}

    // ----- lease -----

    public record LeaseAcquireRequest(
            String account,
            String display_name,
            long   base_version,
            // Lease contract: how often the client promises to heartbeat,
            // and how long the server should hold the lease without a ping.
            // Both are optional on the wire; server clamps to a sane band
            // and uses the agreed values for renew durations.
            Integer heartbeat_interval_seconds,
            Integer lease_seconds
    ) {}

    public record LeaseAcquireResponse(
            String world_id,
            String lease_token,
            long   lease_expires_at,
            // Server echoes the contract it actually agreed to (post-clamp).
            Integer heartbeat_interval_seconds,
            Integer lease_seconds,
            // true when this acquire transitioned a DIRTY world owned by the
            // requesting account back to LEASED — the client is now in a
            // recovery session and the next commit closes out the unsaved
            // changes the server had been preserving.
            Boolean recovery,
            // Hash of the current version's manifest, so the client can
            // diff its local state and upload only the missing objects.
            // Null when the world has no committed version yet.
            String base_manifest_hash
    ) {}

    /** Body of a 423 Locked response from {@code POST /lease/acquire} when
     *  the world is in DIRTY state under a different account. */
    public record RecoveryPendingResponse(
            String reason,
            String owner_display,
            Long   recovery_started_at
    ) {}

    public record LeaseRenewRequest(String lease_token, String client_status) {}
    public record LeaseRenewResponse(long lease_expires_at) {}

    public record LeaseReleaseRequest(String lease_token) {}
    public record LeaseReleaseResponse(boolean ok) {}

    public record RecoveryDiscardRequest(String account) {}
    public record RecoveryDiscardResponse(boolean ok) {}

    // ----- content-addressed objects + manifests -----

    /** Client asks the server which of these object hashes it still needs. */
    public record MissingObjectsRequest(java.util.List<String> hashes) {}
    public record MissingObjectsResponse(java.util.List<String> missing) {}

    /** Response from {@code POST /api/manifests} once the server has stored
     *  the manifest JSON and verified every referenced object exists. */
    public record ManifestUploadResponse(String hash, long total_size_bytes, int entry_count) {}

    // ----- commit -----

    /** Finalise a new version. Server re-checks {@code base_version} and
     *  {@code lease_token} at commit time, then atomically bumps the
     *  world's {@code current_version} and clears the lease. */
    public record CommitRequest(
            String lease_token,
            long   base_version,
            String manifest_hash,
            // Sorted list of mod IDs loaded by the committing client. Server
            // records this on the worlds row so future downloaders can be
            // warned of drift. Null/empty leaves the previous value in place.
            java.util.List<String> mod_set
    ) {}

    public record CommitResponse(
            long   new_version,
            String manifest_hash
    ) {}

    // ----- checkpoint -----

    /** Mid-play checkpoint: same shape as a commit, but the server keeps
     *  the lease held, extends its expiry, and stores a pointer to this
     *  manifest as the world's autosave snapshot. Checkpoints do NOT
     *  bump the published version — the next /checkpoint or /commit
     *  still uses the last committed version as its base_version. */
    public record CheckpointRequest(
            String lease_token,
            long   base_version,
            String manifest_hash,
            // Same semantics as CommitRequest.mod_set; refreshed on every
            // checkpoint so the world record tracks the playing client.
            java.util.List<String> mod_set
    ) {}

    public record CheckpointResponse(
            String manifest_hash,
            long   lease_expires_at
    ) {}

    // ----- invites -----

    /** Owner/admin asks the server to mint a single-use 5-digit code that
     *  grants 'player' role on the world to whoever redeems it. */
    public record InviteCreateRequest(Integer ttl_seconds) {}
    public record InviteCreateResponse(String code, long expires_at) {}

    public record InviteRedeemRequest(String code) {}
    public record InviteRedeemResponse(String world_id, String display_name) {}

    // ----- error envelope -----

    public record ErrorResponse(String error, String message) {}

    // ----- health -----

    public record HealthResponse(
            boolean ok,
            // Server release version string (semver, e.g. "1.0.0").
            // Older servers omit this field; Gson decodes it as null.
            String version,
            String data_dir,
            Boolean auth_required,
            // Bearer-resolved identity, populated when auth_required=true AND
            // the request carried a valid bearer. The client uses this as
            // its source of truth for "who am I?" so the local account_id
            // config setting is just a dev-mode fallback.
            String user_id,
            String user_display,
            // Optional server-state snapshot (added later — older servers
            // leave these null and Gson tolerates the gap).
            Integer leased_count,
            Integer dirty_count,
            Long    live_bytes,
            Long    last_commit_at
    ,
            // How many uploads/downloads the server suggests running at once.
            // Null on older servers.
            Integer parallel_transfers) {}
}
