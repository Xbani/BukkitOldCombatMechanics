/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package kernitus.plugin.OldCombatMechanics.module;

import com.cryptomorin.xseries.XAttribute;
import com.cryptomorin.xseries.XEnchantment;
import kernitus.plugin.OldCombatMechanics.OCMMain;
import kernitus.plugin.OldCombatMechanics.utilities.CompatibilityCapabilities;
import kernitus.plugin.OldCombatMechanics.utilities.compatibility.MythicMobsKnockbackBridge;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Reverts knockback formula to 1.8.
 * Supports configurable knockback profiles and real-time switching.
 * Also disables netherite knockback resistance.
 */
public class ModulePlayerKnockback extends OCMModule {

    private double knockbackHorizontal;
    private double knockbackVertical;
    private double knockbackVerticalLimit;
    private double knockbackExtraHorizontal;
    private double knockbackExtraVertical;
    private boolean netheriteKnockbackResistance;

    private final Map<String, KnockbackProfile> profiles = new LinkedHashMap<>();
    private String activeProfileName = "legacy";
    private KnockbackProfile activeProfile;

    // Knockback override for the next PlayerVelocityEvent.
    // Performance/correctness:
    // - Use a normal HashMap (WeakHashMap can drop entries unpredictably).
    // - Keep entries for at most 1 tick. If PlayerVelocityEvent does not fire, a stale entry must not affect
    //   a later, unrelated velocity event (explosions, plugins, etc.).
    // - Avoid scheduling one task per hit: we run one shared cleanup task only while there is anything pending.
    private final Map<UUID, PendingKnockback> pendingKnockback = new HashMap<>();
    private final MythicMobsKnockbackBridge mythicMobsKnockbackBridge;
    private BukkitTask pendingCleanupTask;
    private long pendingTickCounter;
    private final Attribute knockbackResistanceAttribute = XAttribute.KNOCKBACK_RESISTANCE.get();

    public ModulePlayerKnockback(OCMMain plugin) {
        super(plugin, "old-player-knockback");
        mythicMobsKnockbackBridge = new MythicMobsKnockbackBridge(plugin);
        reload();
    }

    @Override
    public void reload() {
        profiles.clear();

        // 1. Load profiles from configuration if present
        final ConfigurationSection profilesSection = module().getConfigurationSection("profiles");
        if (profilesSection != null) {
            for (String key : profilesSection.getKeys(false)) {
                final ConfigurationSection sec = profilesSection.getConfigurationSection(key);
                if (sec != null) {
                    final double h = sec.getDouble("knockback-horizontal", 0.4);
                    final double v = sec.getDouble("knockback-vertical", 0.4);
                    final double vLimit = sec.getDouble("knockback-vertical-limit", 0.4);
                    final double extraH = sec.getDouble("knockback-extra-horizontal", 0.5);
                    final double extraV = sec.getDouble("knockback-extra-vertical", 0.1);
                    profiles.put(key.toLowerCase(Locale.ROOT), new KnockbackProfile(key, h, v, vLimit, extraH, extraV));
                }
            }
        }

        // 2. Ensure built-in standard profiles are available
        ensureDefaultProfiles();

        // 3. Resolve active profile name
        String configuredProfile = module().getString("active-profile", "legacy").toLowerCase(Locale.ROOT);
        if (!profiles.containsKey(configuredProfile)) {
            // Backwards compatibility with flat config if profile is missing
            final double h = module().getDouble("knockback-horizontal", 0.4);
            final double v = module().getDouble("knockback-vertical", 0.4);
            final double vLimit = module().getDouble("knockback-vertical-limit", 0.4);
            final double extraH = module().getDouble("knockback-extra-horizontal", 0.5);
            final double extraV = module().getDouble("knockback-extra-vertical", 0.1);
            final KnockbackProfile flatProfile = new KnockbackProfile("legacy", h, v, vLimit, extraH, extraV);
            profiles.put("legacy", flatProfile);
            configuredProfile = "legacy";
        }

        setActiveProfileInternal(configuredProfile);

        netheriteKnockbackResistance = module().getBoolean("enable-knockback-resistance", false)
                && CompatibilityCapabilities.isKnockbackResistanceAvailable();
    }

    private void ensureDefaultProfiles() {
        if (!profiles.containsKey("legacy")) {
            profiles.put("legacy", new KnockbackProfile("legacy", 0.4, 0.4, 0.4, 0.5, 0.1));
        }
        if (!profiles.containsKey("soup")) {
            profiles.put("soup", new KnockbackProfile("soup", 0.5274, 0.361375, 0.4, 0.327, 0.0));
        }
        if (!profiles.containsKey("combo")) {
            profiles.put("combo", new KnockbackProfile("combo", 0.36, 0.32, 0.36, 0.42, 0.05));
        }
        if (!profiles.containsKey("potpvp")) {
            profiles.put("potpvp", new KnockbackProfile("potpvp", 0.46, 0.38, 0.39, 0.45, 0.08));
        }
        if (!profiles.containsKey("sumo")) {
            profiles.put("sumo", new KnockbackProfile("sumo", 0.56, 0.34, 0.38, 0.62, 0.04));
        }
        if (!profiles.containsKey("minigame")) {
            profiles.put("minigame", new KnockbackProfile("minigame", 0.38, 0.44, 0.45, 0.48, 0.12));
        }
    }

    private boolean setActiveProfileInternal(String name) {
        if (name == null) return false;
        final String key = name.toLowerCase(Locale.ROOT);
        final KnockbackProfile profile = profiles.get(key);
        if (profile == null) return false;

        this.activeProfileName = profile.getName();
        this.activeProfile = profile;
        this.knockbackHorizontal = profile.getHorizontal();
        this.knockbackVertical = profile.getVertical();
        this.knockbackVerticalLimit = profile.getVerticalLimit();
        this.knockbackExtraHorizontal = profile.getExtraHorizontal();
        this.knockbackExtraVertical = profile.getExtraVertical();
        return true;
    }

    public boolean setActiveProfile(String name) {
        final boolean changed = setActiveProfileInternal(name);
        if (changed) {
            module().set("active-profile", this.activeProfileName);
            // Also update flat values for config persistence
            module().set("knockback-horizontal", this.knockbackHorizontal);
            module().set("knockback-vertical", this.knockbackVertical);
            module().set("knockback-vertical-limit", this.knockbackVerticalLimit);
            module().set("knockback-extra-horizontal", this.knockbackExtraHorizontal);
            module().set("knockback-extra-vertical", this.knockbackExtraVertical);
        }
        return changed;
    }

    public KnockbackProfile getActiveProfile() {
        return activeProfile;
    }

    public String getActiveProfileName() {
        return activeProfileName;
    }

    public Set<String> getAvailableProfileNames() {
        return Collections.unmodifiableSet(profiles.keySet());
    }

    public Map<String, KnockbackProfile> getProfiles() {
        return Collections.unmodifiableMap(profiles);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent e) {
        pendingKnockback.remove(e.getPlayer().getUniqueId());
        stopCleanupTaskIfIdle();
    }

    // Vanilla does its own knockback, so we need to set it again.
    // priority = lowest because we are ignoring the existing velocity, which could
    // break other plugins
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerVelocityEvent(PlayerVelocityEvent event) {
        final UUID uuid = event.getPlayer().getUniqueId();
        final PendingKnockback pending = pendingKnockback.remove(uuid);
        if (pending == null) return;
        if (mythicMobsKnockbackBridge.consumeNoKnockback(uuid, pending.sourceId)) {
            stopCleanupTaskIfIdle();
            return;
        }
        event.setVelocity(pending.velocity);
        stopCleanupTaskIfIdle();
    }

    @EventHandler
    public void onEntityDamage(EntityDamageEvent event) {
        // Disable netherite kb, the knockback resistance attribute makes the velocity
        // event not be called
        final Entity entity = event.getEntity();
        if (!(entity instanceof Player) || netheriteKnockbackResistance)
            return;
        final Player damagee = (Player) entity;
        if (!damagee.isOnline())
            return;

        // This depends on the attacker's combat mode
        if (event.getCause() == EntityDamageEvent.DamageCause.ENTITY_ATTACK
                && event instanceof EntityDamageByEntityEvent) {
            final Entity damager = ((EntityDamageByEntityEvent) event).getDamager();
            if (!isEnabled(damager))
                return;
        } else {
            if (!isEnabled(damagee))
                return;
        }

        final AttributeInstance attribute = knockbackResistanceAttribute == null ? null : damagee.getAttribute(knockbackResistanceAttribute);
        if (attribute == null) return;
        attribute.getModifiers().forEach(attribute::removeModifier);
    }

    // Monitor priority because we don't modify anything here, but apply on velocity
    // change event
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityDamageEntity(EntityDamageByEntityEvent event) {
        final Entity damager = event.getDamager();
        if (!(damager instanceof LivingEntity))
            return;
        final LivingEntity attacker = (LivingEntity) damager;

        final Entity damagee = event.getEntity();
        if (!(damagee instanceof Player))
            return;
        final Player victim = (Player) damagee;

        if (event.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK)
            return;
        if (event.getDamage(EntityDamageEvent.DamageModifier.BLOCKING) > 0)
            return;

        if (attacker instanceof HumanEntity) {
            if (!isEnabled(attacker))
                return;
        } else if (!isEnabled(victim))
            return;

        // Figure out base knockback direction
        Location attackerLocation = attacker.getLocation();
        Location victimLocation = victim.getLocation();
        double d0 = attackerLocation.getX() - victimLocation.getX();
        double d1;

        for (d1 = attackerLocation.getZ() - victimLocation.getZ(); d0 * d0
                + d1 * d1 < 1.0E-4D; d1 = (Math.random() - Math.random()) * 0.01D) {
            d0 = (Math.random() - Math.random()) * 0.01D;
        }

        final double magnitude = Math.sqrt(d0 * d0 + d1 * d1);

        // Get player knockback before any friction is applied
        final Vector playerVelocity = victim.getVelocity();

        // Apply friction, then add base knockback
        playerVelocity.setX((playerVelocity.getX() / 2) - (d0 / magnitude * knockbackHorizontal));
        playerVelocity.setY((playerVelocity.getY() / 2) + knockbackVertical);
        playerVelocity.setZ((playerVelocity.getZ() / 2) - (d1 / magnitude * knockbackHorizontal));

        // Calculate bonus knockback for sprinting or knockback enchantment levels
        final EntityEquipment equipment = attacker.getEquipment();
        if (equipment != null) {
            final ItemStack heldItem = equipment.getItemInMainHand().getType() == Material.AIR
                    ? equipment.getItemInOffHand()
                    : equipment.getItemInMainHand();

            int bonusKnockback;
            if (XEnchantment.KNOCKBACK.getEnchant() == null) {
                bonusKnockback = 0;
            } else {
                bonusKnockback = heldItem.getEnchantmentLevel(XEnchantment.KNOCKBACK.getEnchant());
            }
            if (attacker instanceof Player && ((Player) attacker).isSprinting()) {
                bonusKnockback++;
            }

            if (playerVelocity.getY() > knockbackVerticalLimit)
                playerVelocity.setY(knockbackVerticalLimit);

            if (bonusKnockback > 0) { // Apply bonus knockback
                playerVelocity.add(new Vector((-Math.sin(attacker.getLocation().getYaw() * 3.1415927F / 180.0F) *
                        (float) bonusKnockback * knockbackExtraHorizontal), knockbackExtraVertical,
                        Math.cos(attacker.getLocation().getYaw() * 3.1415927F / 180.0F) *
                                (float) bonusKnockback * knockbackExtraHorizontal));
            }
        }

        if (netheriteKnockbackResistance) {
            // Allow netherite to affect the horizontal knockback. Each piece of armour
            // yields 10% resistance
            final AttributeInstance attribute = knockbackResistanceAttribute == null ? null : victim.getAttribute(knockbackResistanceAttribute);
            if (attribute != null) {
                final double resistance = 1 - attribute.getValue();
                playerVelocity.multiply(new Vector(resistance, 1, resistance));
            }
        }

        final UUID victimId = victim.getUniqueId();
        if (mythicMobsKnockbackBridge.consumeNoKnockback(victimId, attacker.getUniqueId())) {
            return;
        }

        // Knockback is sent immediately in 1.8+, there is no reason to send packets
        // manually
        pendingKnockback.put(victimId, new PendingKnockback(playerVelocity, attacker.getUniqueId(), pendingTickCounter + 1));
        ensureCleanupTaskRunning();
    }

    private void ensureCleanupTaskRunning() {
        if (pendingCleanupTask != null) return;
        pendingTickCounter = 0;

        // Delay by 1 tick so we never expire entries in the same tick they were created.
        pendingCleanupTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            pendingTickCounter++;
            if (pendingKnockback.isEmpty()) {
                stopCleanupTaskIfIdle();
                return;
            }

            final Iterator<Map.Entry<UUID, PendingKnockback>> it = pendingKnockback.entrySet().iterator();
            while (it.hasNext()) {
                final PendingKnockback pending = it.next().getValue();
                if (pending == null || pending.expiresAtTick <= pendingTickCounter) {
                    it.remove();
                }
            }

            stopCleanupTaskIfIdle();
        }, 1L, 1L);
    }

    private void stopCleanupTaskIfIdle() {
        if (pendingCleanupTask == null) return;
        if (!pendingKnockback.isEmpty()) return;
        pendingCleanupTask.cancel();
        pendingCleanupTask = null;
    }

    public static final class KnockbackProfile {
        private final String name;
        private final double horizontal;
        private final double vertical;
        private final double verticalLimit;
        private final double extraHorizontal;
        private final double extraVertical;

        public KnockbackProfile(String name, double horizontal, double vertical, double verticalLimit,
                                double extraHorizontal, double extraVertical) {
            this.name = name;
            this.horizontal = horizontal;
            this.vertical = vertical;
            this.verticalLimit = verticalLimit;
            this.extraHorizontal = extraHorizontal;
            this.extraVertical = extraVertical;
        }

        public String getName() {
            return name;
        }

        public double getHorizontal() {
            return horizontal;
        }

        public double getVertical() {
            return vertical;
        }

        public double getVerticalLimit() {
            return verticalLimit;
        }

        public double getExtraHorizontal() {
            return extraHorizontal;
        }

        public double getExtraVertical() {
            return extraVertical;
        }
    }

    private static final class PendingKnockback {
        private final Vector velocity;
        private final UUID sourceId;
        private final long expiresAtTick;

        private PendingKnockback(Vector velocity, UUID sourceId, long expiresAtTick) {
            // Defensive clone: callers may re-use/mutate the Vector instance.
            this.velocity = velocity == null ? new Vector() : velocity.clone();
            this.sourceId = sourceId;
            this.expiresAtTick = expiresAtTick;
        }
    }
}
