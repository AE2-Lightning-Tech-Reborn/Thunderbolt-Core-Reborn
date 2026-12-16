package local.tbprobe;

import java.lang.reflect.Proxy;
import java.util.List;

import com.mojang.serialization.Lifecycle;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.item.alchemy.PotionBrewing;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.level.storage.WritableLevelData;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.ticks.LevelTickAccess;

/** AE2 needs a logical server Level for its simulation queue. No world or chunks are loaded. */
final class ProbeLevel extends Level {
    ProbeLevel(HolderLookup.Provider registries) {
        super((WritableLevelData) Proxy.newProxyInstance(WritableLevelData.class.getClassLoader(),
                        new Class<?>[] { WritableLevelData.class }, (p, m, a) -> { throw unsupported(); }),
                OVERWORLD, damageRegistry(registries),
                registries.lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(BuiltinDimensionTypes.OVERWORLD),
                () -> InactiveProfiler.INSTANCE, false, false, 0L, 512);
    }

    private static RegistryAccess damageRegistry(HolderLookup.Provider lookups) {
        var registry = new MappedRegistry<DamageType>(Registries.DAMAGE_TYPE, Lifecycle.stable());
        lookups.lookupOrThrow(Registries.DAMAGE_TYPE).listElements().forEach(
                entry -> registry.register(entry.key(), entry.value(), RegistrationInfo.BUILT_IN));
        return new RegistryAccess.ImmutableRegistryAccess(List.of(registry.freeze()));
    }

    private static AssertionError unsupported() {
        return new AssertionError("Unexpected world access during planning");
    }

    @Override public void sendBlockUpdated(BlockPos p, BlockState old, BlockState next, int flags) { throw unsupported(); }
    @Override public void playSeededSound(Player p, Entity e, Holder<SoundEvent> sound,
            SoundSource source, float volume, float pitch, long seed) { throw unsupported(); }
    @Override public void playSeededSound(Player p, double x, double y, double z, Holder<SoundEvent> sound,
            SoundSource source, float volume, float pitch, long seed) { throw unsupported(); }
    @Override public TickRateManager tickRateManager() { throw unsupported(); }
    @Override public float getDayTimePerTick() { throw unsupported(); }
    @Override public float getDayTimeFraction() { throw unsupported(); }
    @Override public void setDayTimeFraction(float fraction) { throw unsupported(); }
    @Override public String gatherChunkSourceStats() { throw unsupported(); }
    @Override public Entity getEntity(int id) { throw unsupported(); }
    @Override public MapItemSavedData getMapData(MapId id) { throw unsupported(); }
    @Override public void setMapData(MapId id, MapItemSavedData data) { throw unsupported(); }
    @Override public MapId getFreeMapId() { throw unsupported(); }
    @Override public void destroyBlockProgress(int id, BlockPos p, int progress) { throw unsupported(); }
    @Override public Scoreboard getScoreboard() { throw unsupported(); }
    @Override public RecipeManager getRecipeManager() { throw unsupported(); }
    @Override public PotionBrewing potionBrewing() { throw unsupported(); }
    @Override public void setDayTimePerTick(float time) { throw unsupported(); }
    @Override public ChunkSource getChunkSource() { throw unsupported(); }
    @Override public void levelEvent(Player player, int event, BlockPos p, int data) { throw unsupported(); }
    @Override public void gameEvent(Holder<GameEvent> event, Vec3 pos, GameEvent.Context ctx) { throw unsupported(); }
    @Override public LevelTickAccess<Block> getBlockTicks() { throw unsupported(); }
    @Override public LevelTickAccess<Fluid> getFluidTicks() { throw unsupported(); }
    @Override public List<? extends Player> players() { throw unsupported(); }
    @Override public Holder<Biome> getUncachedNoiseBiome(int x, int y, int z) { throw unsupported(); }
    @Override public FeatureFlagSet enabledFeatures() { throw unsupported(); }
    @Override public float getShade(Direction side, boolean shade) { throw unsupported(); }
    @Override protected LevelEntityGetter<Entity> getEntities() { throw unsupported(); }
}
