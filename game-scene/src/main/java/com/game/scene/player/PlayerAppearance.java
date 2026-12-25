package com.game.scene.player;

import com.game.player.store.state.AppearanceRequestReceipt;
import com.game.player.store.state.AppearanceState;
import com.game.player.store.state.CosmeticGiftPendingDeliveryState;
import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 玩家角色形象的永久收藏位图、1 小时免费试用位图、在途试用态与幂等回执（当前永久形象存于 {@code player.appearance_id}）。
 *
 * <p>位图采用紧凑字节低位在前格式（第 i 位在 {@code bytes[i / 8]} 的 {@code 1 << (i % 8)}），
 * 与 C++ {@code bit_index_util.h} 完全一致；仅在置位时按需扩容，完整保留未知高位 bit 及消息级未知字段。
 */
public final class PlayerAppearance {

    public static final int MAX_RECENT_REQUESTS = 32;
    public static final int KIND_SWITCH = 1;
    public static final int KIND_START_TRIAL = 2;
    public static final int KIND_FREE_SWITCH = 3;
    public static final int KIND_EQUIP_PET_COSMETIC = 4;
    public static final int KIND_EQUIP_SKILL_VFX = 5;

    public enum IdempotencyVerdict { NEW, REPLAY, MISMATCH }

    private record Receipt(long clientRequestId, int kind, String targetAppearanceId, long seq) { }

    private byte[] ownedBits;
    private byte[] trialUsedBits;
    private byte[] petCosmeticOwnedBits;
    private byte[] skillVfxOwnedBits;
    private final java.util.TreeMap<Integer, Integer> equippedSkillVfx;
    private byte[] showcaseCosmeticOwnedBits;
    private final java.util.TreeMap<Integer, Integer> equippedShowcaseCosmetics;
    private String trialAppearanceId;
    private long trialExpiresAt;
    private long switchSeq;
    private long lightCardTrialWeekStartMs;
    private int lightCardTrialUsed;
    private long celebrationFortunePoints;
    private int celebrationCheerReceived;
    private long cosmeticGiftWeekStartMs;
    private int cosmeticGiftSentCount;
    /** 送礼方发件箱：灵石已扣、受赠方收件箱还没确认收下的赠礼。条目不可变，只整条增删。 */
    private final List<CosmeticGiftPendingDeliveryState> pendingGiftDeliveries;
    private long nextReceiptSeq;
    private final Map<Long, Receipt> receipts;
    private final UnknownFieldSet unknownFields;

    private PlayerAppearance(byte[] ownedBits, byte[] trialUsedBits, byte[] petCosmeticOwnedBits,
                             byte[] skillVfxOwnedBits, java.util.TreeMap<Integer, Integer> equippedSkillVfx,
                             byte[] showcaseCosmeticOwnedBits,
                             java.util.TreeMap<Integer, Integer> equippedShowcaseCosmetics,
                             String trialAppearanceId, long trialExpiresAt,
                             long switchSeq, long lightCardTrialWeekStartMs, int lightCardTrialUsed,
                             long celebrationFortunePoints, int celebrationCheerReceived,
                             long cosmeticGiftWeekStartMs, int cosmeticGiftSentCount,
                             List<CosmeticGiftPendingDeliveryState> pendingGiftDeliveries,
                             Map<Long, Receipt> receipts, long nextReceiptSeq,
                             UnknownFieldSet unknownFields) {
        this.ownedBits = ownedBits;
        this.trialUsedBits = trialUsedBits;
        this.petCosmeticOwnedBits = petCosmeticOwnedBits;
        this.skillVfxOwnedBits = skillVfxOwnedBits;
        this.equippedSkillVfx = equippedSkillVfx;
        this.showcaseCosmeticOwnedBits = showcaseCosmeticOwnedBits;
        this.equippedShowcaseCosmetics = equippedShowcaseCosmetics;
        this.trialAppearanceId = trialAppearanceId == null ? "" : trialAppearanceId;
        this.trialExpiresAt = trialExpiresAt;
        this.switchSeq = switchSeq;
        this.lightCardTrialWeekStartMs = lightCardTrialWeekStartMs;
        this.lightCardTrialUsed = lightCardTrialUsed;
        this.celebrationFortunePoints = celebrationFortunePoints;
        this.celebrationCheerReceived = celebrationCheerReceived;
        this.cosmeticGiftWeekStartMs = cosmeticGiftWeekStartMs;
        this.cosmeticGiftSentCount = cosmeticGiftSentCount;
        this.pendingGiftDeliveries = pendingGiftDeliveries;
        this.receipts = receipts;
        this.nextReceiptSeq = nextReceiptSeq;
        this.unknownFields = unknownFields == null ? UnknownFieldSet.getDefaultInstance() : unknownFields;
    }

    public static PlayerAppearance empty() {
        return new PlayerAppearance(new byte[0], new byte[0], new byte[0], new byte[0],
                new java.util.TreeMap<>(Integer::compareUnsigned),
                new byte[0], new java.util.TreeMap<>(Integer::compareUnsigned),
                "", 0, 0, 0L, 0, 0L, 0, 0L, 0, new ArrayList<>(), new LinkedHashMap<>(), 1,
                UnknownFieldSet.getDefaultInstance());
    }

    public static PlayerAppearance restore(AppearanceState state) {
        if (state == null) {
            return empty();
        }
        Map<Long, Receipt> map = new LinkedHashMap<>();
        long maxSeq = 0;
        var sorted = state.getRecentRequestsList().stream()
                .sorted(Comparator.comparingLong(AppearanceRequestReceipt::getSeq))
                .toList();
        for (AppearanceRequestReceipt r : sorted) {
            if (r.getClientRequestId() != 0) {
                map.put(r.getClientRequestId(), new Receipt(
                        r.getClientRequestId(), r.getKind(), r.getTargetAppearanceId(), r.getSeq()));
                if (Long.compareUnsigned(r.getSeq(), maxSeq) > 0) {
                    maxSeq = r.getSeq();
                }
            }
        }
        java.util.TreeMap<Integer, Integer> vfxMap = new java.util.TreeMap<>(Integer::compareUnsigned);
        state.getEquippedSkillVfxMap().forEach((skillId, cosmeticId) -> {
            if (skillId != 0 && cosmeticId != 0) {
                vfxMap.put(skillId, cosmeticId);
            }
        });
        java.util.TreeMap<Integer, Integer> showcaseMap = new java.util.TreeMap<>(Integer::compareUnsigned);
        state.getEquippedShowcaseCosmeticsMap().forEach((slotKind, cosmeticId) -> {
            if (slotKind != 0 && cosmeticId != 0) {
                showcaseMap.put(slotKind, cosmeticId);
            }
        });
        return new PlayerAppearance(
                state.getOwnedBits().toByteArray(),
                state.getTrialUsedBits().toByteArray(),
                state.getPetCosmeticOwnedBits().toByteArray(),
                state.getSkillVfxOwnedBits().toByteArray(),
                vfxMap,
                state.getShowcaseCosmeticOwnedBits().toByteArray(),
                showcaseMap,
                state.getTrialAppearanceId(),
                state.getTrialExpiresAt(),
                state.getSwitchSeq(),
                state.getLightCardTrialWeekStartMs(),
                state.getLightCardTrialUsed(),
                state.getCelebrationFortunePoints(),
                state.getCelebrationCheerReceived(),
                state.getCosmeticGiftWeekStartMs(),
                state.getCosmeticGiftSentCount(),
                new ArrayList<>(state.getCosmeticGiftPendingDeliveriesList()),
                map,
                maxSeq + 1,
                state.getUnknownFields());
    }

    public boolean isPristine() {
        return ownedBits.length == 0
                && trialUsedBits.length == 0
                && petCosmeticOwnedBits.length == 0
                && skillVfxOwnedBits.length == 0
                && equippedSkillVfx.isEmpty()
                && showcaseCosmeticOwnedBits.length == 0
                && equippedShowcaseCosmetics.isEmpty()
                && trialAppearanceId.isEmpty()
                && trialExpiresAt == 0
                && switchSeq == 0
                && lightCardTrialWeekStartMs == 0
                && lightCardTrialUsed == 0
                && celebrationFortunePoints == 0
                && celebrationCheerReceived == 0
                && cosmeticGiftWeekStartMs == 0
                && cosmeticGiftSentCount == 0
                && pendingGiftDeliveries.isEmpty()
                && receipts.isEmpty()
                && unknownFields.asMap().isEmpty();
    }

    public byte[] ownedBitsCopy() {
        return Arrays.copyOf(ownedBits, ownedBits.length);
    }

    public byte[] trialUsedBitsCopy() {
        return Arrays.copyOf(trialUsedBits, trialUsedBits.length);
    }

    public byte[] petCosmeticOwnedBitsCopy() {
        return Arrays.copyOf(petCosmeticOwnedBits, petCosmeticOwnedBits.length);
    }

    public byte[] skillVfxOwnedBitsCopy() {
        return Arrays.copyOf(skillVfxOwnedBits, skillVfxOwnedBits.length);
    }

    public boolean isPetCosmeticOwned(int bitIndex) {
        return isBitSet(petCosmeticOwnedBits, bitIndex);
    }

    public void markPetCosmeticOwned(int bitIndex) {
        petCosmeticOwnedBits = setBit(petCosmeticOwnedBits, bitIndex);
    }

    public boolean isSkillVfxOwned(int bitIndex) {
        return isBitSet(skillVfxOwnedBits, bitIndex);
    }

    public void markSkillVfxOwned(int bitIndex) {
        skillVfxOwnedBits = setBit(skillVfxOwnedBits, bitIndex);
    }

    public Map<Integer, Integer> equippedSkillVfxView() {
        return java.util.Collections.unmodifiableMap(equippedSkillVfx);
    }

    public int equippedSkillVfx(int skillTableId) {
        return equippedSkillVfx.getOrDefault(skillTableId, 0);
    }

    public void setEquippedSkillVfx(int skillTableId, int cosmeticId) {
        if (cosmeticId == 0) {
            equippedSkillVfx.remove(skillTableId);
        } else {
            equippedSkillVfx.put(skillTableId, cosmeticId);
        }
    }

    public String trialAppearanceId() {
        return trialAppearanceId;
    }

    public long trialExpiresAt() {
        return trialExpiresAt;
    }

    public long switchSeq() {
        return switchSeq;
    }

    public boolean isTrialActive(long nowSec) {
        return !trialAppearanceId.isEmpty() && Long.compareUnsigned(trialExpiresAt, nowSec) > 0;
    }

    public String effectiveAppearance(String permanentAppearanceId, long nowSec) {
        return isTrialActive(nowSec) ? trialAppearanceId : (permanentAppearanceId == null ? "" : permanentAppearanceId);
    }

    public static boolean isBitSet(byte[] bits, int bitIndex) {
        if (bitIndex < 0 || bits == null) {
            return false;
        }
        int byteIdx = bitIndex >>> 3;
        return byteIdx < bits.length && ((bits[byteIdx] & (1 << (bitIndex & 7))) != 0);
    }

    public static byte[] setBit(byte[] bits, int bitIndex) {
        if (bitIndex < 0) {
            throw new IllegalArgumentException("bitIndex must be non-negative: " + bitIndex);
        }
        int byteIdx = bitIndex >>> 3;
        byte[] out = bits.length <= byteIdx ? Arrays.copyOf(bits, byteIdx + 1) : bits;
        out[byteIdx] = (byte) (out[byteIdx] | (1 << (bitIndex & 7)));
        return out;
    }

    public static byte[] clearBit(byte[] bits, int bitIndex) {
        if (bitIndex < 0 || bits == null) {
            return bits == null ? new byte[0] : bits;
        }
        int byteIdx = bitIndex >>> 3;
        if (byteIdx >= bits.length) {
            return trimTrailingZeros(bits);
        }
        byte[] out = Arrays.copyOf(bits, bits.length);
        out[byteIdx] = (byte) (out[byteIdx] & ~(1 << (bitIndex & 7)));
        return trimTrailingZeros(out);
    }

    private static byte[] trimTrailingZeros(byte[] bits) {
        int end = bits.length;
        while (end > 0 && bits[end - 1] == 0) {
            end--;
        }
        return end == bits.length ? bits : Arrays.copyOf(bits, end);
    }

    public byte[] showcaseCosmeticOwnedBitsCopy() {
        return Arrays.copyOf(showcaseCosmeticOwnedBits, showcaseCosmeticOwnedBits.length);
    }

    public boolean isShowcaseCosmeticOwned(int bitIndex) {
        return isBitSet(showcaseCosmeticOwnedBits, bitIndex);
    }

    public void markShowcaseCosmeticOwned(int bitIndex) {
        showcaseCosmeticOwnedBits = setBit(showcaseCosmeticOwnedBits, bitIndex);
    }

    public void clearShowcaseCosmeticOwned(int bitIndex) {
        showcaseCosmeticOwnedBits = clearBit(showcaseCosmeticOwnedBits, bitIndex);
    }

    public void clearOwned(int bitIndex) {
        ownedBits = clearBit(ownedBits, bitIndex);
    }

    public void clearPetCosmeticOwned(int bitIndex) {
        petCosmeticOwnedBits = clearBit(petCosmeticOwnedBits, bitIndex);
    }

    public void clearSkillVfxOwned(int bitIndex) {
        skillVfxOwnedBits = clearBit(skillVfxOwnedBits, bitIndex);
    }

    public Map<Integer, Integer> equippedShowcaseCosmeticsView() {
        return java.util.Collections.unmodifiableMap(equippedShowcaseCosmetics);
    }

    public int equippedShowcaseCosmetic(int slotKind) {
        return equippedShowcaseCosmetics.getOrDefault(slotKind, 0);
    }

    public void setEquippedShowcaseCosmetic(int slotKind, int cosmeticId) {
        if (cosmeticId == 0) {
            equippedShowcaseCosmetics.remove(slotKind);
        } else {
            equippedShowcaseCosmetics.put(slotKind, cosmeticId);
        }
    }

    public void unequipShowcaseCosmeticId(int cosmeticId) {
        equippedShowcaseCosmetics.values().removeIf(v -> v == cosmeticId);
    }

    public void unequipSkillVfxId(int cosmeticId) {
        equippedSkillVfx.values().removeIf(v -> v == cosmeticId);
    }

    public long celebrationFortunePoints() {
        return celebrationFortunePoints;
    }

    public long addCelebrationFortunePoints(long delta) {
        if (delta > 0L) {
            celebrationFortunePoints += delta;
        }
        return celebrationFortunePoints;
    }

    public int celebrationCheerReceived() {
        return celebrationCheerReceived;
    }

    public int incrementCelebrationCheerReceived() {
        return ++celebrationCheerReceived;
    }

    public int cosmeticGiftSentForWeek(long weekStartMs) {
        if (Long.compareUnsigned(cosmeticGiftWeekStartMs, weekStartMs) < 0) {
            return 0;
        }
        return cosmeticGiftSentCount;
    }

    public int incrementCosmeticGiftSent(long weekStartMs) {
        if (Long.compareUnsigned(weekStartMs, cosmeticGiftWeekStartMs) > 0) {
            cosmeticGiftWeekStartMs = weekStartMs;
            cosmeticGiftSentCount = 0;
        }
        return ++cosmeticGiftSentCount;
    }

    public List<CosmeticGiftPendingDeliveryState> pendingGiftDeliveriesView() {
        return Collections.unmodifiableList(pendingGiftDeliveries);
    }

    /** 没有这张礼单返回 {@code null}（结局已经落过）。 */
    public CosmeticGiftPendingDeliveryState pendingGiftDelivery(long giftOrderId) {
        for (CosmeticGiftPendingDeliveryState delivery : pendingGiftDeliveries) {
            if (delivery.getGiftOrderId() == giftOrderId) {
                return delivery;
            }
        }
        return null;
    }

    public void addPendingGiftDelivery(CosmeticGiftPendingDeliveryState delivery) {
        pendingGiftDeliveries.add(delivery);
    }

    public void removePendingGiftDelivery(long giftOrderId) {
        pendingGiftDeliveries.removeIf(delivery -> delivery.getGiftOrderId() == giftOrderId);
    }

    public boolean isOwned(int bitIndex) {
        return isBitSet(ownedBits, bitIndex);
    }

    public void markOwned(int bitIndex) {
        ownedBits = setBit(ownedBits, bitIndex);
    }

    public boolean isTrialUsed(int bitIndex) {
        return isBitSet(trialUsedBits, bitIndex);
    }

    public void markTrialUsed(int bitIndex) {
        trialUsedBits = setBit(trialUsedBits, bitIndex);
    }

    public void startTrial(String targetAppearanceId, int bitIndex, long expiresAtSec) {
        markTrialUsed(bitIndex);
        this.trialAppearanceId = targetAppearanceId;
        this.trialExpiresAt = expiresAtSec;
    }

    /** B4 槽位 3 激励视频额外 1 小时试穿：仅写临时试穿态，绝不置位永久拥有位图或免费试用位图。 */
    public void startAdTrial(String targetAppearanceId, long expiresAtSec) {
        this.trialAppearanceId = targetAppearanceId;
        this.trialExpiresAt = expiresAtSec;
    }

    public int lightCardTrialUsedForWeek(long weekStartMs) {
        if (Long.compareUnsigned(lightCardTrialWeekStartMs, weekStartMs) < 0) {
            return 0;
        }
        return lightCardTrialUsed;
    }

    public void startLightCardExtraTrial(String targetAppearanceId, long expiresAtSec, long weekStartMs) {
        if (Long.compareUnsigned(weekStartMs, lightCardTrialWeekStartMs) > 0) {
            lightCardTrialWeekStartMs = weekStartMs;
            lightCardTrialUsed = 0;
        }
        lightCardTrialUsed++;
        this.trialAppearanceId = targetAppearanceId;
        this.trialExpiresAt = expiresAtSec;
    }

    public void clearTrial() {
        this.trialAppearanceId = "";
        this.trialExpiresAt = 0;
    }

    public void incrementSwitchSeq() {
        this.switchSeq++;
    }

    public IdempotencyVerdict checkIdempotency(long clientRequestId, int kind, String targetAppearanceId) {
        if (clientRequestId == 0) {
            return IdempotencyVerdict.NEW;
        }
        Receipt existing = receipts.get(clientRequestId);
        if (existing == null) {
            return IdempotencyVerdict.NEW;
        }
        if (existing.kind() == kind && existing.targetAppearanceId().equals(targetAppearanceId)) {
            return IdempotencyVerdict.REPLAY;
        }
        return IdempotencyVerdict.MISMATCH;
    }

    public void rememberIdempotency(long clientRequestId, int kind, String targetAppearanceId) {
        if (clientRequestId == 0 || receipts.containsKey(clientRequestId)) {
            return;
        }
        while (receipts.size() >= MAX_RECENT_REQUESTS) {
            Long oldestKey = receipts.keySet().iterator().next();
            receipts.remove(oldestKey);
        }
        receipts.put(clientRequestId, new Receipt(clientRequestId, kind, targetAppearanceId, nextReceiptSeq++));
    }

    public AppearanceState toState() {
        AppearanceState.Builder builder = AppearanceState.newBuilder().setUnknownFields(unknownFields);
        if (ownedBits.length > 0) {
            builder.setOwnedBits(ByteString.copyFrom(ownedBits));
        }
        if (trialUsedBits.length > 0) {
            builder.setTrialUsedBits(ByteString.copyFrom(trialUsedBits));
        }
        if (petCosmeticOwnedBits.length > 0) {
            builder.setPetCosmeticOwnedBits(ByteString.copyFrom(petCosmeticOwnedBits));
        }
        if (skillVfxOwnedBits.length > 0) {
            builder.setSkillVfxOwnedBits(ByteString.copyFrom(skillVfxOwnedBits));
        }
        if (!equippedSkillVfx.isEmpty()) {
            builder.putAllEquippedSkillVfx(equippedSkillVfx);
        }
        if (!trialAppearanceId.isEmpty()) {
            builder.setTrialAppearanceId(trialAppearanceId);
        }
        if (trialExpiresAt != 0) {
            builder.setTrialExpiresAt(trialExpiresAt);
        }
        if (switchSeq != 0) {
            builder.setSwitchSeq(switchSeq);
        }
        if (lightCardTrialWeekStartMs != 0) {
            builder.setLightCardTrialWeekStartMs(lightCardTrialWeekStartMs);
        }
        if (lightCardTrialUsed != 0) {
            builder.setLightCardTrialUsed(lightCardTrialUsed);
        }
        if (showcaseCosmeticOwnedBits.length > 0) {
            builder.setShowcaseCosmeticOwnedBits(ByteString.copyFrom(showcaseCosmeticOwnedBits));
        }
        if (!equippedShowcaseCosmetics.isEmpty()) {
            builder.putAllEquippedShowcaseCosmetics(equippedShowcaseCosmetics);
        }
        if (celebrationFortunePoints != 0L) {
            builder.setCelebrationFortunePoints(celebrationFortunePoints);
        }
        if (celebrationCheerReceived != 0) {
            builder.setCelebrationCheerReceived(celebrationCheerReceived);
        }
        if (cosmeticGiftWeekStartMs != 0) {
            builder.setCosmeticGiftWeekStartMs(cosmeticGiftWeekStartMs);
        }
        if (cosmeticGiftSentCount != 0) {
            builder.setCosmeticGiftSentCount(cosmeticGiftSentCount);
        }
        builder.addAllCosmeticGiftPendingDeliveries(pendingGiftDeliveries);
        for (Receipt r : receipts.values()) {
            builder.addRecentRequests(AppearanceRequestReceipt.newBuilder()
                    .setClientRequestId(r.clientRequestId())
                    .setKind(r.kind())
                    .setTargetAppearanceId(r.targetAppearanceId())
                    .setSeq(r.seq())
                    .build());
        }
        return builder.build();
    }
}
