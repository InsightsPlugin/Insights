package dev.frankheijden.insights.listeners;

import dev.frankheijden.insights.api.InsightsPlugin;
import dev.frankheijden.insights.api.objects.wrappers.ScanObject;
import io.papermc.paper.event.entity.EntityBreakByEntityEvent;
import io.papermc.paper.event.entity.EntityBreakEvent;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.TNTPrimeEvent;

public class PaperEntityListener extends EntityListener {

    public PaperEntityListener(InsightsPlugin plugin) {
        super(plugin);
    }

    /**
     * Handles the EntityRemoveFromWorldEvent as "catch-all" for entity removals.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemove(com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent event) {
        handleEntityRemoveFromWorld(event.getEntity());
    }

    /**
     * Handles the EntityBreakEvent for Cushions.
     * Hanging entities also fire this event, but those are handled through the HangingBreakEvent.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityBreak(EntityBreakEvent event) {
        Entity entity = event.getEntity();
        if (entity instanceof Hanging) return;

        Entity remover = event instanceof EntityBreakByEntityEvent byEntityEvent ? byEntityEvent.getRemover() : null;
        handleEntityBreak(entity, remover);
    }

    /**
     * Handles the TNTPrimeEvent for ignited TNT blocks.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTNTPrime(TNTPrimeEvent event) {
        var primingEntity = event.getPrimingEntity();
        var block = event.getBlock();

        if (primingEntity instanceof Player) {
            var player = (Player) primingEntity;

            handleRemoval(player, block.getLocation(), ScanObject.of(block.getType()), 1, false);
        } else {
            handleModification(block, -1);
        }
    }
}
