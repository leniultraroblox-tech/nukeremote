package com.example.nukeremote;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.item.v1.FabricItemSettings;
import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemGroups;
import net.minecraft.item.ItemStack;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * MOD FABRIC 1.20.1 : TÉLÉCOMMANDE NUCLÉAIRE
 *
 * Ce fichier regroupe la logique Serveur (ModInitializer) et Client (ClientModInitializer).
 * Dans ton fabric.mod.json, déclare :
 * "entrypoints": {
 *   "main": ["com.example.nukeremote.NukeRemoteMod"],
 *   "client": ["com.example.nukeremote.NukeRemoteMod$ClientInit"]
 * }
 */
public class NukeRemoteMod implements ModInitializer {

    public static final String MOD_ID = "nukeremote";

    // Identifiants réseau (Paquets Client <-> Serveur)
    public static final Identifier PACKET_TRIGGER_NUKE = new Identifier(MOD_ID, "trigger_nuke");
    public static final Identifier PACKET_SCREEN_EFFECT = new Identifier(MOD_ID, "screen_effect");

    // Enregistrement de l'item Télécommande
    public static final Item NUKE_REMOTE = new RemoteItem(new FabricItemSettings().maxCount(1));

    // Liste des séquences nucléaires actives côté serveur
    private static final List<ActiveNukeSequence> ACTIVE_SEQUENCES = new ArrayList<>();

    @Override
    public void onInitialize() {
        // 1. Enregistrement de l'item dans le jeu
        Registry.register(Registries.ITEM, new Identifier(MOD_ID, "nuke_remote"), NUKE_REMOTE);

        // Ajout dans l'onglet Combat en mode Créatif
        ItemGroupEvents.modifyEntriesEvent(ItemGroups.COMBAT).register(entries -> entries.add(NUKE_REMOTE));

        // 2. Réception du paquet quand le joueur clique sur "BOMBE NUCLÉAIRE" dans l'interface
        ServerPlayNetworking.registerGlobalReceiver(PACKET_TRIGGER_NUKE, (server, player, handler, buf, responseSender) -> {
            BlockPos targetPos = buf.readBlockPos();
            server.execute(() -> {
                ServerWorld world = player.getServerWorld();
                // Lance la cinématique au-dessus du bloc visé
                ACTIVE_SEQUENCES.add(new ActiveNukeSequence(world, targetPos, player));
            });
        });

        // 3. Tick serveur pour animer la chute, le silence, et l'explosion
        ServerTickEvents.END_SERVER_TICK.register(this::onServerTick);
    }

    private void onServerTick(MinecraftServer server) {
        Iterator<ActiveNukeSequence> it = ACTIVE_SEQUENCES.iterator();
        while (it.hasNext()) {
            ActiveNukeSequence seq = it.next();
            if (seq.tick()) {
                it.remove(); // Séquence terminée
            }
        }
    }

    /**
     * Envoie un effet de caméra (tremblement / flash) à tous les joueurs proches
     */
    private static void broadcastScreenEffect(ServerWorld world, BlockPos center, float shakeIntensity, int flashTicks) {
        double maxDist = 200.0;
        for (ServerPlayerEntity p : world.getPlayers()) {
            if (p.squaredDistanceTo(center.getX(), center.getY(), center.getZ()) <= maxDist * maxDist) {
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeFloat(shakeIntensity);
                buf.writeInt(flashTicks);
                ServerPlayNetworking.send(p, PACKET_SCREEN_EFFECT, buf);
            }
        }
    }

    // =========================================================================
    // ITEM : LA TÉLÉCOMMANDE
    // =========================================================================
    public static class RemoteItem extends Item {
        public RemoteItem(Settings settings) {
            super(settings);
        }

        @Override
        public TypedActionResult<ItemStack> use(World world, PlayerEntity user, Hand hand) {
            if (world.isClient) {
                // Calcule le bloc que le joueur regarde (jusqu'à 120 blocs de distance)
                HitResult hit = user.raycast(120.0, 0.0f, false);
                BlockPos target = BlockPos.ofFloored(hit.getPos());
                // Ouvre l'interface graphique côté client
                ClientInit.openRemoteScreen(target);
            }
            return TypedActionResult.success(user.getStackInHand(hand));
        }
    }

    // =========================================================================
    // LOGIQUE CINÉMATIQUE DE LA BOMBE NUCLÉAIRE (SERVEUR)
    // =========================================================================
    private static class ActiveNukeSequence {
        private final ServerWorld world;
        private final BlockPos impactPos;
        private final ServerPlayerEntity owner;

        private int phase = 0; // 0: Chute, 1: Silence (<1s), 2: DROP & Onde de choc, 3: Champignon
        private int timer = 0;
        private double missileY;

        public ActiveNukeSequence(ServerWorld world, BlockPos impactPos, ServerPlayerEntity owner) {
            this.world = world;
            this.impactPos = impactPos;
            this.owner = owner;
            this.missileY = impactPos.getY() + 110.0; // Apparaît très haut dans le ciel

            // SFX d'alerte au lancement
            world.playSound(null, impactPos, SoundEvents.ENTITY_WITHER_SPAWN, SoundCategory.MASTER, 4.0f, 0.5f);
            world.playSound(null, impactPos, SoundEvents.ITEM_ELYTRA_FLYING, SoundCategory.MASTER, 5.0f, 0.6f);
        }

        /**
         * @return true quand toute la cinématique est terminée
         */
        public boolean tick() {
            timer++;

            // -----------------------------------------------------------------
            // PHASE 0 : LE MISSILE TOMBE DU CIEL
            // -----------------------------------------------------------------
            if (phase == 0) {
                missileY -= 3.2; // Chute ultra rapide

                // Traînée de feu et de fumée épaisse
                world.spawnParticles(ParticleTypes.CAMPFIRE_SIGNAL_SMOKE, impactPos.getX() + 0.5, missileY + 2, impactPos.getZ() + 0.5, 12, 0.4, 1.5, 0.4, 0.05);
                world.spawnParticles(ParticleTypes.FLAME, impactPos.getX() + 0.5, missileY, impactPos.getZ() + 0.5, 20, 0.6, 0.8, 0.6, 0.08);
                world.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, impactPos.getX() + 0.5, missileY - 1, impactPos.getZ() + 0.5, 10, 0.3, 0.5, 0.3, 0.05);

                // Sifflement qui accélère / baisse de pitch avant l'impact
                if (timer % 4 == 0) {
                    float pitch = Math.max(0.3f, 2.0f - (timer * 0.05f));
                    world.playSound(null, impactPos.getX(), missileY, impactPos.getZ(), SoundEvents.ENTITY_FIREWORK_ROCKET_LAUNCH, SoundCategory.MASTER, 5.0f, pitch);
                }

                // Quand il touche le sol -> Transition vers le SILENCE
                if (missileY <= impactPos.getY() + 1) {
                    phase = 1;
                    timer = 0;
                    // Petit flash blanc + immobilisation dramatique
                    broadcastScreenEffect(world, impactPos, 0.2f, 14);
                }
                return false;
            }

            // -----------------------------------------------------------------
            // PHASE 1 : SILENCE DRAMATIQUE (14 ticks = 0.7 seconde)
            // -----------------------------------------------------------------
            if (phase == 1) {
                // On coupe les sons brutaux pendant 0.7s, juste une petite sphère d'énergie qui se comprime
                world.spawnParticles(ParticleTypes.END_ROD, impactPos.getX() + 0.5, impactPos.getY() + 1.5, impactPos.getZ() + 0.5, 8, 1.5, 1.5, 1.5, -0.1);
                if (timer >= 14) {
                    phase = 2;
                    timer = 0;
                    triggerHugeDrop();
                }
                return false;
            }

            // -----------------------------------------------------------------
            // PHASE 2 : ÉNORME ONDE DE CHOC (Expansion rapide)
            // -----------------------------------------------------------------
            if (phase == 2) {
                double radius = timer * 4.5; // L'onde s'étend très vite
                spawnShockwaveRing(radius, impactPos.getY() + 1.5);
                pushEntitiesInRing(radius);

                // Destruction massive progressive du terrain
                if (timer <= 8) {
                    carveCraterSlice((int) (timer * 3.5));
                }

                if (timer >= 20) {
                    phase = 3;
                    timer = 0;
                }
                return false;
            }

            // -----------------------------------------------------------------
            // PHASE 3 : CHAMPIGNON ATOMIQUE & RETOMBÉES
            // -----------------------------------------------------------------
            if (phase == 3) {
                spawnMushroomCloud(timer);
                if (timer == 1) {
                    // Second grondement sourd
                    world.playSound(null, impactPos, SoundEvents.ENTITY_ENDER_DRAGON_DEATH, SoundCategory.MASTER, 6.0f, 0.35f);
                }
                return timer >= 60; // Fin après 3 secondes de champignon
            }

            return true;
        }

        private void triggerHugeDrop() {
            // SFX MASSIF : Superposition de sons graves pour un énorme "BOOM / DROP"
            world.playSound(null, impactPos, SoundEvents.ENTITY_GENERIC_EXPLODE, SoundCategory.MASTER, 10.0f, 0.25f);
            world.playSound(null, impactPos, SoundEvents.ENTITY_GENERIC_EXPLODE, SoundCategory.MASTER, 10.0f, 0.5f);
            world.playSound(null, impactPos, SoundEvents.ENTITY_LIGHTNING_BOLT_THUNDER, SoundCategory.MASTER, 10.0f, 0.4f);
            world.playSound(null, impactPos, SoundEvents.ENTITY_WARDEN_SONIC_BOOM, SoundCategory.MASTER, 8.0f, 0.3f);

            // Énorme tremblement de caméra + flash aveuglant
            broadcastScreenEffect(world, impactPos, 3.8f, 22);

            // Boule de feu centrale
            world.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, impactPos.getX() + 0.5, impactPos.getY() + 2, impactPos.getZ() + 0.5, 45, 6.0, 4.0, 6.0, 0.0);
            world.spawnParticles(ParticleTypes.FLASH, impactPos.getX() + 0.5, impactPos.getY() + 3, impactPos.getZ() + 0.5, 10, 4.0, 4.0, 4.0, 0.0);
        }

        private void spawnShockwaveRing(double radius, double y) {
            int points = Math.max(36, (int) (radius * 4));
            for (int i = 0; i < points; i++) {
                double angle = (2.0 * Math.PI * i) / points;
                double px = impactPos.getX() + 0.5 + Math.cos(angle) * radius;
                double pz = impactPos.getZ() + 0.5 + Math.sin(angle) * radius;

                world.spawnParticles(ParticleTypes.SONIC_BOOM, px, y, pz, 1, 0, 0, 0, 0);
                world.spawnParticles(ParticleTypes.CAMPFIRE_COSY_SMOKE, px, y + 0.5, pz, 2, 0.4, 0.5, 0.4, 0.05);
                world.spawnParticles(ParticleTypes.FLAME, px, y, pz, 1, 0.2, 0.2, 0.2, 0.05);
            }
        }

        private void pushEntitiesInRing(double radius) {
            Box box = new Box(impactPos).expand(radius + 4, 30, radius + 4);
            List<Entity> entities = world.getOtherEntities(null, box);
            Vec3d centerVec = Vec3d.ofCenter(impactPos);

            for (Entity e : entities) {
                double dist = e.getPos().distanceTo(centerVec);
                if (Math.abs(dist - radius) <= 8.0) {
                    Vec3d dir = e.getPos().subtract(centerVec).normalize();
                    double power = Math.max(1.2, 4.5 - (dist / 25.0));
                    e.addVelocity(dir.x * power, 1.3, dir.z * power);
                    e.velocityModified = true;

                    if (e instanceof LivingEntity living && e != owner) {
                        living.damage(world.getDamageSources().explosion(owner, owner), (float) Math.max(12.0, 90.0 - dist));
                        living.setOnFireFor(8);
                    }
                }
            }
        }

        private void carveCraterSlice(int maxR) {
            int startR = Math.max(0, maxR - 4);
            for (int x = -maxR; x <= maxR; x++) {
                for (int z = -maxR; z <= maxR; z++) {
                    double dXZ = Math.sqrt(x * x + z * z);
                    if (dXZ >= startR && dXZ <= maxR) {
                        for (int y = -12; y <= 14; y++) {
                            double d = Math.sqrt(x * x + (y * 1.6) * (y * 1.6) + z * z);
                            if (d <= maxR) {
                                BlockPos p = impactPos.add(x, y, z);
                                if (!world.getBlockState(p).isAir() && world.getBlockState(p).getHardness(world, p) >= 0) {
                                    // Laisse parfois du feu au fond du cratère
                                    if (y < -4 && world.random.nextFloat() < 0.08f) {
                                        world.setBlockState(p, Blocks.FIRE.getDefaultState());
                                    } else {
                                        world.setBlockState(p, Blocks.AIR.getDefaultState(), 2);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        private void spawnMushroomCloud(int t) {
            // Colonne montante
            double height = Math.min(48, t * 1.8);
            world.spawnParticles(ParticleTypes.LARGE_SMOKE, impactPos.getX() + 0.5, impactPos.getY() + height * 0.5, impactPos.getZ() + 0.5, 25, 3.5, height * 0.35, 3.5, 0.04);
            world.spawnParticles(ParticleTypes.FLAME, impactPos.getX() + 0.5, impactPos.getY() + height * 0.3, impactPos.getZ() + 0.5, 10, 2.5, height * 0.2, 2.5, 0.03);

            // Chapeau du champignon
            double capRadius = 12 + (t * 0.35);
            double capY = impactPos.getY() + height;
            for (int i = 0; i < 24; i++) {
                double a = world.random.nextDouble() * Math.PI * 2;
                double r = world.random.nextDouble() * capRadius;
                double px = impactPos.getX() + 0.5 + Math.cos(a) * r;
                double pz = impactPos.getZ() + 0.5 + Math.sin(a) * r;
                world.spawnParticles(ParticleTypes.CAMPFIRE_SIGNAL_SMOKE, px, capY, pz, 2, 1.5, 2.0, 1.5, 0.02);
                if (i % 3 == 0) {
                    world.spawnParticles(ParticleTypes.LAVA, px, capY - 2, pz, 1, 1.0, 1.0, 1.0, 0.0);
                }
            }
        }
    }

    // =========================================================================
    // CÔTÉ CLIENT : INTERFACE (GUI) & EFFETS DE CAMÉRA (TREMBLEMENT / FLASH)
    // =========================================================================
    public static class ClientInit implements ClientModInitializer {
        private static float cameraShake = 0.0f;
        private static int flashTicks = 0;

        @Override
        public void onInitializeClient() {
            // Réception des effets de caméra envoyés par le serveur
            ClientPlayNetworking.registerGlobalReceiver(PACKET_SCREEN_EFFECT, (client, handler, buf, responseSender) -> {
                float shake = buf.readFloat();
                int flash = buf.readInt();
                client.execute(() -> {
                    cameraShake = Math.max(cameraShake, shake);
                    flashTicks = Math.max(flashTicks, flash);
                });
            });

            // Application du tremblement de caméra à chaque tick client
            ClientTickEvents.END_CLIENT_TICK.register(client -> {
                if (client.player != null && cameraShake > 0.01f) {
                    float rx = (client.world.random.nextFloat() - 0.5f) * 2.0f * cameraShake;
                    float ry = (client.world.random.nextFloat() - 0.5f) * 2.0f * cameraShake;
                    client.player.setYaw(client.player.getYaw() + rx);
                    client.player.setPitch(client.player.getPitch() + ry);
                    cameraShake *= 0.88f; // Diminution progressive
                }
                if (flashTicks > 0) {
                    flashTicks--;
                }
            });
        }

        public static void openRemoteScreen(BlockPos targetPos) {
            MinecraftClient.getInstance().setScreen(new RemoteControlScreen(targetPos));
        }
    }

    // =========================================================================
    // INTERFACE GRAPHIQUE (GUI) DE LA TÉLÉCOMMANDE
    // =========================================================================
    public static class RemoteControlScreen extends Screen {
        private final BlockPos targetPos;

        protected RemoteControlScreen(BlockPos targetPos) {
            super(Text.literal("TÉLÉCOMMANDE TACTIQUE"));
            this.targetPos = targetPos;
        }

        @Override
        protected void init() {
            int centerX = this.width / 2;
            int centerY = this.height / 2;
            int btnW = 140;
            int btnH = 40;
            int gap = 12;

            // --- CASE 1 : BOMBE NUCLÉAIRE (ACTIVE) ---
            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("☢ BOMBE NUCLÉAIRE").formatted(Formatting.RED, Formatting.BOLD),
                    button -> {
                        PacketByteBuf buf = PacketByteBufs.create();
                        buf.writeBlockPos(targetPos);
                        ClientPlayNetworking.send(PACKET_TRIGGER_NUKE, buf);
                        this.close(); // Ferme l'interface pour profiter de la cinématique !
                    }
            ).dimensions(centerX - btnW - gap / 2, centerY - btnH - gap / 2, btnW, btnH).build());

            // --- CASE 2 : EMPLACEMENT FUTUR ---
            ButtonWidget slot2 = ButtonWidget.builder(
                    Text.literal("🔒 [FRAPPE ORBITALE]").formatted(Formatting.GRAY),
                    b -> {}
            ).dimensions(centerX + gap / 2, centerY - btnH - gap / 2, btnW, btnH).build();
            slot2.active = false;
            this.addDrawableChild(slot2);

            // --- CASE 3 : EMPLACEMENT FUTUR ---
            ButtonWidget slot3 = ButtonWidget.builder(
                    Text.literal("🔒 [TROU NOIR]").formatted(Formatting.GRAY),
                    b -> {}
            ).dimensions(centerX - btnW - gap / 2, centerY + gap / 2, btnW, btnH).build();
            slot3.active = false;
            this.addDrawableChild(slot3);

            // --- CASE 4 : EMPLACEMENT FUTUR ---
            ButtonWidget slot4 = ButtonWidget.builder(
                    Text.literal("🔒 [TEMPÊTE EMP]").formatted(Formatting.GRAY),
                    b -> {}
            ).dimensions(centerX + gap / 2, centerY + gap / 2, btnW, btnH).build();
            slot4.active = false;
            this.addDrawableChild(slot4);
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            // Fond sombre translucide
            this.renderBackground(context);

            int cx = this.width / 2;
            int cy = this.height / 2;

            // Panneau central moderne
            context.fill(cx - 165, cy - 82, cx + 165, cy + 72, 0xCC12141A);
            context.drawBorder(cx - 165, cy - 82, 330, 154, 0xFFEF4444);

            // Titre & coordonnées ciblées
            context.drawCenteredTextWithShadow(this.textRenderer, this.title, cx, cy - 68, 0xFFFF5555);
            String coords = "Cible verrouillée : " + targetPos.getX() + ", " + targetPos.getY() + ", " + targetPos.getZ();
            context.drawCenteredTextWithShadow(this.textRenderer, Text.literal(coords).formatted(Formatting.YELLOW), cx, cy + 56, 0xFFFFFF);

            super.render(context, mouseX, mouseY, delta);
        }

        @Override
        public boolean shouldPause() {
            return false; // Le monde continue de tourner
        }
    }
}