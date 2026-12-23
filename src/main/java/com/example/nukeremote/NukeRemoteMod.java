package com.example.nukeremote;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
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

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * MOD FABRIC 1.20.1 : TÉLÉCOMMANDE NUCLÉAIRE (V2 : Vraie Cinématique & Audio Synthétique)
 *
 * - Sons 100% générés sur mesure en Java (Sub-bass DROP, sifflement Doppler, silence total).
 * - Vraie cinématique HUD : Flash blanc aveuglant, vignette thermique, onde de choc écran.
 * - Compatible compilation automatique GitHub Actions sans fichier .ogg externe requis.
 */
public class NukeRemoteMod implements ModInitializer {

    public static final String MOD_ID = "nukeremote";

    // Identifiants réseau (Client <-> Serveur)
    public static final Identifier PACKET_TRIGGER_NUKE = new Identifier(MOD_ID, "trigger_nuke");
    public static final Identifier PACKET_CINEMATIC_EVENT = new Identifier(MOD_ID, "cinematic_event");

    // Item Télécommande
    public static final Item NUKE_REMOTE = new RemoteItem(new FabricItemSettings().maxCount(1));

    // Séquences actives
    private static final List<ActiveNukeSequence> ACTIVE_SEQUENCES = new ArrayList<>();

    @Override
    public void onInitialize() {
        Registry.register(Registries.ITEM, new Identifier(MOD_ID, "nuke_remote"), NUKE_REMOTE);
        ItemGroupEvents.modifyEntriesEvent(ItemGroups.COMBAT).register(entries -> entries.add(NUKE_REMOTE));

        ServerPlayNetworking.registerGlobalReceiver(PACKET_TRIGGER_NUKE, (server, player, handler, buf, responseSender) -> {
            BlockPos targetPos = buf.readBlockPos();
            server.execute(() -> {
                ServerWorld world = player.getServerWorld();
                ACTIVE_SEQUENCES.add(new ActiveNukeSequence(world, targetPos, player));
            });
        });

        ServerTickEvents.END_SERVER_TICK.register(this::onServerTick);
    }

    private void onServerTick(MinecraftServer server) {
        Iterator<ActiveNukeSequence> it = ACTIVE_SEQUENCES.iterator();
        while (it.hasNext()) {
            if (it.next().tick()) {
                it.remove();
            }
        }
    }

    /**
     * Envoie une étape de la cinématique aux clients proches :
     * type 0 = Lancement / Sifflement missile
     * type 1 = Impact / Silence total (<0.8s)
     * type 2 = DROP NUCLÉAIRE (Flash blanc + Sub-bass + Tremblement massif)
     * type 3 = Grondement / Onde de choc lointaine
     */
    private static void broadcastCinematic(ServerWorld world, BlockPos center, int eventType, float shakeIntensity, int flashTicks) {
        double maxDist = 250.0;
        for (ServerPlayerEntity p : world.getPlayers()) {
            if (p.squaredDistanceTo(center.getX(), center.getY(), center.getZ()) <= maxDist * maxDist) {
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeInt(eventType);
                buf.writeFloat(shakeIntensity);
                buf.writeInt(flashTicks);
                ServerPlayNetworking.send(p, PACKET_CINEMATIC_EVENT, buf);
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
                HitResult hit = user.raycast(150.0, 0.0f, false);
                BlockPos target = BlockPos.ofFloored(hit.getPos());
                ClientInit.openRemoteScreen(target);
            }
            return TypedActionResult.success(user.getStackInHand(hand));
        }
    }

    // =========================================================================
    // LOGIQUE CINÉMATIQUE (SERVEUR)
    // =========================================================================
    private static class ActiveNukeSequence {
        private final ServerWorld world;
        private final BlockPos impactPos;
        private final ServerPlayerEntity owner;

        private int phase = 0; // 0: Chute, 1: Silence, 2: DROP & Onde de choc, 3: Champignon
        private int timer = 0;
        private double missileY;

        public ActiveNukeSequence(ServerWorld world, BlockPos impactPos, ServerPlayerEntity owner) {
            this.world = world;
            this.impactPos = impactPos;
            this.owner = owner;
            this.missileY = impactPos.getY() + 120.0;

            // Lance le sifflement synthétique de chute côté client
            broadcastCinematic(world, impactPos, 0, 0.4f, 0);
        }

        public boolean tick() {
            timer++;

            // PHASE 0 : CHUTE DU MISSILE
            if (phase == 0) {
                missileY -= 3.4;

                // Noyau lumineux + colonne de fumée massive
                world.spawnParticles(ParticleTypes.FLASH, impactPos.getX() + 0.5, missileY, impactPos.getZ() + 0.5, 2, 0.2, 0.2, 0.2, 0.0);
                world.spawnParticles(ParticleTypes.FLAME, impactPos.getX() + 0.5, missileY + 1, impactPos.getZ() + 0.5, 30, 0.7, 1.2, 0.7, 0.08);
                world.spawnParticles(ParticleTypes.CAMPFIRE_SIGNAL_SMOKE, impactPos.getX() + 0.5, missileY + 4, impactPos.getZ() + 0.5, 16, 0.6, 2.5, 0.6, 0.03);
                world.spawnParticles(ParticleTypes.SOUL_FIRE_FLAME, impactPos.getX() + 0.5, missileY - 1, impactPos.getZ() + 0.5, 12, 0.4, 0.5, 0.4, 0.05);

                if (missileY <= impactPos.getY() + 1.0) {
                    phase = 1;
                    timer = 0;
                    // Phase 1 : SILENCE DRAMATIQUE + micro flash de compression
                    broadcastCinematic(world, impactPos, 1, 0.0f, 6);
                }
                return false;
            }

            // PHASE 1 : SILENCE TOTAL (16 ticks = 0.8 seconde)
            if (phase == 1) {
                // Aspiration visuelle vers le point d'impact
                world.spawnParticles(ParticleTypes.END_ROD, impactPos.getX() + 0.5, impactPos.getY() + 1.5, impactPos.getZ() + 0.5, 14, 2.5, 2.5, 2.5, -0.2);
                world.spawnParticles(ParticleTypes.ELECTRIC_SPARK, impactPos.getX() + 0.5, impactPos.getY() + 1.5, impactPos.getZ() + 0.5, 10, 2.0, 2.0, 2.0, -0.15);

                if (timer >= 16) {
                    phase = 2;
                    timer = 0;
                    triggerHugeDrop();
                }
                return false;
            }

            // PHASE 2 : EXPLOSION & ONDE DE CHOC
            if (phase == 2) {
                double radius = timer * 4.8;
                spawnShockwaveRing(radius, impactPos.getY() + 1.5);
                pushEntitiesInRing(radius);

                if (timer <= 9) {
                    carveCraterSlice((int) (timer * 3.6));
                }

                if (timer >= 22) {
                    phase = 3;
                    timer = 0;
                    broadcastCinematic(world, impactPos, 3, 1.2f, 0);
                }
                return false;
            }

            // PHASE 3 : CHAMPIGNON ATOMIQUE
            if (phase == 3) {
                spawnMushroomCloud(timer);
                return timer >= 70;
            }

            return true;
        }

        private void triggerHugeDrop() {
            // Envoie le DROP audio synthétique + FLASH BLANC PLEIN ÉCRAN + Énorme tremblement
            broadcastCinematic(world, impactPos, 2, 5.2f, 38);

            world.spawnParticles(ParticleTypes.EXPLOSION_EMITTER, impactPos.getX() + 0.5, impactPos.getY() + 2, impactPos.getZ() + 0.5, 60, 8.0, 5.0, 8.0, 0.0);
            world.spawnParticles(ParticleTypes.FLASH, impactPos.getX() + 0.5, impactPos.getY() + 3, impactPos.getZ() + 0.5, 20, 5.0, 5.0, 5.0, 0.0);
        }

        private void spawnShockwaveRing(double radius, double y) {
            int points = Math.max(40, (int) (radius * 4.5));
            for (int i = 0; i < points; i++) {
                double angle = (2.0 * Math.PI * i) / points;
                double px = impactPos.getX() + 0.5 + Math.cos(angle) * radius;
                double pz = impactPos.getZ() + 0.5 + Math.sin(angle) * radius;

                world.spawnParticles(ParticleTypes.SONIC_BOOM, px, y, pz, 1, 0, 0, 0, 0);
                world.spawnParticles(ParticleTypes.CAMPFIRE_COSY_SMOKE, px, y + 0.6, pz, 2, 0.4, 0.5, 0.4, 0.05);
                if (i % 2 == 0) {
                    world.spawnParticles(ParticleTypes.FLAME, px, y, pz, 1, 0.2, 0.2, 0.2, 0.04);
                }
            }
        }

        private void pushEntitiesInRing(double radius) {
            Box box = new Box(impactPos).expand(radius + 6, 35, radius + 6);
            List<Entity> entities = world.getOtherEntities(null, box);
            Vec3d centerVec = Vec3d.ofCenter(impactPos);

            for (Entity e : entities) {
                double dist = e.getPos().distanceTo(centerVec);
                if (Math.abs(dist - radius) <= 9.0) {
                    Vec3d dir = e.getPos().subtract(centerVec).normalize();
                    double power = Math.max(1.4, 4.8 - (dist / 25.0));
                    e.addVelocity(dir.x * power, 1.4, dir.z * power);
                    e.velocityModified = true;

                    if (e instanceof LivingEntity living && e != owner) {
                        living.damage(world.getDamageSources().explosion(owner, owner), (float) Math.max(15.0, 100.0 - dist));
                        living.setOnFireFor(10);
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
                        for (int y = -13; y <= 14; y++) {
                            double d = Math.sqrt(x * x + (y * 1.6) * (y * 1.6) + z * z);
                            if (d <= maxR) {
                                BlockPos p = impactPos.add(x, y, z);
                                if (!world.getBlockState(p).isAir() && world.getBlockState(p).getHardness(world, p) >= 0) {
                                    if (y < -5 && world.random.nextFloat() < 0.08f) {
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
            double height = Math.min(54, t * 2.0);
            world.spawnParticles(ParticleTypes.LARGE_SMOKE, impactPos.getX() + 0.5, impactPos.getY() + height * 0.5, impactPos.getZ() + 0.5, 30, 4.0, height * 0.35, 4.0, 0.04);
            world.spawnParticles(ParticleTypes.FLAME, impactPos.getX() + 0.5, impactPos.getY() + height * 0.3, impactPos.getZ() + 0.5, 12, 2.5, height * 0.2, 2.5, 0.03);

            double capRadius = 14 + (t * 0.38);
            double capY = impactPos.getY() + height;
            for (int i = 0; i < 28; i++) {
                double a = world.random.nextDouble() * Math.PI * 2;
                double r = world.random.nextDouble() * capRadius;
                double px = impactPos.getX() + 0.5 + Math.cos(a) * r;
                double pz = impactPos.getZ() + 0.5 + Math.sin(a) * r;
                world.spawnParticles(ParticleTypes.CAMPFIRE_SIGNAL_SMOKE, px, capY, pz, 2, 1.8, 2.2, 1.8, 0.02);
                if (i % 3 == 0) {
                    world.spawnParticles(ParticleTypes.LAVA, px, capY - 2, pz, 1, 1.0, 1.0, 1.0, 0.0);
                }
            }
        }
    }

    // =========================================================================
    // MOTEUR AUDIO SYNTHÉTIQUE (SONS 100% CRÉÉS SUR MESURE EN JAVA)
    // =========================================================================
    public static class SynthAudioEngine {
        private static final float SAMPLE_RATE = 44100.0f;

        /**
         * Sifflement de missile réaliste (baisse de fréquence + bruit d'air)
         */
        public static void playMissileWhistle() {
            new Thread(() -> {
                double duration = 1.65;
                int totalSamples = (int) (duration * SAMPLE_RATE);
                byte[] buffer = new byte[totalSamples];
                Random rand = new Random();
                double phase = 0.0;

                for (int i = 0; i < totalSamples; i++) {
                    double t = i / SAMPLE_RATE;
                    double progress = t / duration;
                    // Effet Doppler : passe de 1650 Hz à 180 Hz
                    double freq = 1650.0 * Math.pow(0.11, progress);
                    phase += 2.0 * Math.PI * freq / SAMPLE_RATE;

                    double whistle = Math.sin(phase) * 0.55;
                    double airNoise = (rand.nextDouble() * 2.0 - 1.0) * 0.28 * progress;
                    double env = Math.min(1.0, progress * 3.0) * (1.0 - Math.pow(progress, 6.0));

                    double sample = (whistle + airNoise) * env;
                    buffer[i] = (byte) Math.max(-127, Math.min(127, sample * 115.0));
                }
                playBuffer(buffer);
            }, "NukeAudio-Whistle").start();
        }

        /**
         * ÉNORME DROP NUCLÉAIRE (Sub-bass 28Hz-90Hz + Saturation + Bruit d'explosion)
         */
        public static void playNukeDrop() {
            new Thread(() -> {
                double duration = 4.2;
                int totalSamples = (int) (duration * SAMPLE_RATE);
                byte[] buffer = new byte[totalSamples];
                Random rand = new Random();
                double subPhase = 0.0;
                double lowNoise = 0.0;

                for (int i = 0; i < totalSamples; i++) {
                    double t = i / SAMPLE_RATE;
                    double progress = t / duration;

                    // Sub-bass DROP ultra lourd (95 Hz -> 28 Hz)
                    double freq = 28.0 + 67.0 * Math.exp(-t * 3.8);
                    subPhase += 2.0 * Math.PI * freq / SAMPLE_RATE;
                    double sub = Math.sin(subPhase) * Math.exp(-t * 0.9);

                    // Bruit blanc filtré passe-bas pour le souffle massif
                    double white = rand.nextDouble() * 2.0 - 1.0;
                    lowNoise = lowNoise * 0.88 + white * 0.12;
                    double blast = lowNoise * Math.exp(-t * 0.75) * 1.4;

                    // Punch initial à l'impact
                    double transientHit = (t < 0.08) ? (white * (1.0 - t / 0.08) * 1.2) : 0.0;

                    // Soft clipping (saturation cinématique)
                    double raw = (sub * 1.15 + blast + transientHit);
                    double saturated = Math.tanh(raw * 1.8) * Math.min(1.0, (1.0 - progress) * 2.5);

                    buffer[i] = (byte) Math.max(-127, Math.min(127, saturated * 127.0));
                }
                playBuffer(buffer);
            }, "NukeAudio-Drop").start();
        }

        /**
         * Grondement lointain d'onde de choc
         */
        public static void playRumbleTail() {
            new Thread(() -> {
                double duration = 3.0;
                int totalSamples = (int) (duration * SAMPLE_RATE);
                byte[] buffer = new byte[totalSamples];
                Random rand = new Random();
                double lp = 0.0;

                for (int i = 0; i < totalSamples; i++) {
                    double t = i / SAMPLE_RATE;
                    double white = rand.nextDouble() * 2.0 - 1.0;
                    lp = lp * 0.96 + white * 0.04;
                    double env = Math.sin(Math.PI * (t / duration));
                    double sample = Math.tanh(lp * 5.0) * env * 0.75;
                    buffer[i] = (byte) Math.max(-127, Math.min(127, sample * 115.0));
                }
                playBuffer(buffer);
            }, "NukeAudio-Rumble").start();
        }

        private static void playBuffer(byte[] buffer) {
            try {
                AudioFormat format = new AudioFormat(SAMPLE_RATE, 8, 1, true, false);
                SourceDataLine line = AudioSystem.getSourceDataLine(format);
                line.open(format);
                line.start();
                line.write(buffer, 0, buffer.length);
                line.drain();
                line.close();
            } catch (Exception ignored) {
                // Ignore silencieusement si la machine n'a pas de sortie audio
            }
        }
    }

    // =========================================================================
    // CÔTÉ CLIENT : VRAIE CINÉMATIQUE HUD (FLASH + VIGNETTE) & TREMBLEMENT
    // =========================================================================
    public static class ClientInit implements ClientModInitializer {
        private static float cameraShake = 0.0f;
        private static int flashTicks = 0;
        private static int maxFlashTicks = 1;
        private static int vignetteTicks = 0;

        @Override
        public void onInitializeClient() {
            // Réception des événements cinématiques
            ClientPlayNetworking.registerGlobalReceiver(PACKET_CINEMATIC_EVENT, (client, handler, buf, responseSender) -> {
                int eventType = buf.readInt();
                float shake = buf.readFloat();
                int flash = buf.readInt();

                client.execute(() -> {
                    cameraShake = Math.max(cameraShake, shake);
                    if (flash > 0) {
                        flashTicks = Math.max(flashTicks, flash);
                        maxFlashTicks = Math.max(1, flash);
                    }

                    // Déclenche le son synthétique sur mesure
                    if (eventType == 0) {
                        SynthAudioEngine.playMissileWhistle();
                    } else if (eventType == 1) {
                        // SILENCE DRAMATIQUE : coupe les sons du jeu pendant 0.8s
                        client.getSoundManager().stopAll();
                    } else if (eventType == 2) {
                        vignetteTicks = 50;
                        SynthAudioEngine.playNukeDrop();
                    } else if (eventType == 3) {
                        SynthAudioEngine.playRumbleTail();
                    }
                });
            });

            // Tremblement de caméra
            ClientTickEvents.END_CLIENT_TICK.register(client -> {
                if (client.player != null && cameraShake > 0.01f) {
                    float rx = (client.world.random.nextFloat() - 0.5f) * 2.2f * cameraShake;
                    float ry = (client.world.random.nextFloat() - 0.5f) * 2.2f * cameraShake;
                    client.player.setYaw(client.player.getYaw() + rx);
                    client.player.setPitch(client.player.getPitch() + ry);
                    cameraShake *= 0.88f;
                }
                if (flashTicks > 0) flashTicks--;
                if (vignetteTicks > 0) vignetteTicks--;
            });

            // VRAI RENDU CINÉMATIQUE PLEIN ÉCRAN (FLASH BLANC + ONDE DE CHOC)
            HudRenderCallback.EVENT.register((DrawContext drawContext, float tickDelta) -> {
                int w = drawContext.getScaledWindowWidth();
                int h = drawContext.getScaledWindowHeight();

                // Flash blanc aveuglant
                if (flashTicks > 0) {
                    float alphaRatio = (float) flashTicks / (float) maxFlashTicks;
                    int alpha = Math.min(255, (int) (alphaRatio * 245));
                    int color = (alpha << 24) | 0xFFFDF2;
                    drawContext.fill(0, 0, w, h, color);
                }

                // Vignette thermique orange/rouge pendant le souffle
                if (vignetteTicks > 0) {
                    float aRatio = (float) vignetteTicks / 50.0f;
                    int borderAlpha = (int) (aRatio * 120);
                    int orange = (borderAlpha << 24) | 0xFF5500;
                    int thickness = Math.max(8, (int) (aRatio * 36));

                    drawContext.fill(0, 0, w, thickness, orange);
                    drawContext.fill(0, h - thickness, w, h, orange);
                    drawContext.fill(0, thickness, thickness, h - thickness, orange);
                    drawContext.fill(w - thickness, thickness, w, h - thickness, orange);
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

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("☢ BOMBE NUCLÉAIRE").formatted(Formatting.RED, Formatting.BOLD),
                    button -> {
                        PacketByteBuf buf = PacketByteBufs.create();
                        buf.writeBlockPos(targetPos);
                        ClientPlayNetworking.send(PACKET_TRIGGER_NUKE, buf);
                        this.close();
                    }
            ).dimensions(centerX - btnW - gap / 2, centerY - btnH - gap / 2, btnW, btnH).build());

            ButtonWidget slot2 = ButtonWidget.builder(
                    Text.literal("🔒 [FRAPPE ORBITALE]").formatted(Formatting.GRAY),
                    b -> {}
            ).dimensions(centerX + gap / 2, centerY - btnH - gap / 2, btnW, btnH).build();
            slot2.active = false;
            this.addDrawableChild(slot2);

            ButtonWidget slot3 = ButtonWidget.builder(
                    Text.literal("🔒 [TROU NOIR]").formatted(Formatting.GRAY),
                    b -> {}
            ).dimensions(centerX - btnW - gap / 2, centerY + gap / 2, btnW, btnH).build();
            slot3.active = false;
            this.addDrawableChild(slot3);

            ButtonWidget slot4 = ButtonWidget.builder(
                    Text.literal("🔒 [TEMPÊTE EMP]").formatted(Formatting.GRAY),
                    b -> {}
            ).dimensions(centerX + gap / 2, centerY + gap / 2, btnW, btnH).build();
            slot4.active = false;
            this.addDrawableChild(slot4);
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            this.renderBackground(context);

            int cx = this.width / 2;
            int cy = this.height / 2;

            context.fill(cx - 165, cy - 82, cx + 165, cy + 72, 0xCC12141A);
            context.drawBorder(cx - 165, cy - 82, 330, 154, 0xFFEF4444);

            context.drawCenteredTextWithShadow(this.textRenderer, this.title, cx, cy - 68, 0xFFFF5555);
            String coords = "Cible verrouillée : " + targetPos.getX() + ", " + targetPos.getY() + ", " + targetPos.getZ();
            context.drawCenteredTextWithShadow(this.textRenderer, Text.literal(coords).formatted(Formatting.YELLOW), cx, cy + 56, 0xFFFFFF);

            super.render(context, mouseX, mouseY, delta);
        }

        @Override
        public boolean shouldPause() {
            return false;
        }
    }
}