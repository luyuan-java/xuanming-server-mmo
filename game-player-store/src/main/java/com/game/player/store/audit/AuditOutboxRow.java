package com.game.player.store.audit;

/** 从 {@code player_audit_outbox} 读回的一行（同一片、同一种类内按主键后三列定位）。 */
public record AuditOutboxRow(long createdMs, long playerId, long recordId, byte[] payload) {
}
