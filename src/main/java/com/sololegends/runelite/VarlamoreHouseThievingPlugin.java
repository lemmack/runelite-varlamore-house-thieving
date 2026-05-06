package com.sololegends.runelite;

import java.awt.geom.AffineTransform;
import java.awt.image.AffineTransformOp;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.stream.Collectors;

import javax.imageio.ImageIO;

import com.google.inject.Inject;
import com.google.inject.Provides;
import com.sololegends.panel.NextUpOverlayPanel;
import com.sololegends.runelite.data.Houses;
import com.sololegends.runelite.data.Houses.House;

import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.*;
import net.runelite.api.widgets.Widget;
import net.runelite.client.Notifier;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.config.Notification;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.overlay.OverlayManager;

@Slf4j
@PluginDescriptor(name = "House Thieving Varlamore", description = "Highlights useful things when robbing houses in Varlamore", tags = {
		"thieving", "houses", "varlamore", "wealthy", "citizen" })
public class VarlamoreHouseThievingPlugin extends Plugin {

	public static final int LAVINIA_ID = 13312;
	public static final int VICTOR_ID = 13313;
	public static final int CAIUS_ID = 13314;
	public static final String WEALTHY_CITIZEN_NAME = "Wealthy citizen";
	private static final int LEO_ID = 13306;
	private static final String LEO_NAME = "Leo";
	private static final String DISTRACTION_MESSAGE = "You notice an urchin distract a wealthy citizen nearby.";
	private static final int WEALTHY_CITIZEN_DISTRACTION_ANIMATION = 857;
	private static final int WEALTHY_CITIZEN_DISTRACTION_ALTERNATE_ANIMATION = 865;
	private static final long DISTRACTED_CITIZEN_DURATION = 25_000;

	public static final int LOCKED_DOOR_ID = 51998;
	public static final int UNLOCKED_DOOR_ID = 51999;
	public static final int ESCAPE_WINDOW_ID = 52998;

	public static final int VALUABLE_VALUE = 55;
	public static final int VALUABLE_GLORY_VALUE = 65;
	public static final int TIME_UNTIL_RETURN = 0;
	public static final int TILE_WIDTH = 128;
	public static final int DISTANCE_DOOR = 8 * TILE_WIDTH;
	public static final int DISTANCE_DOOR_AWAY = 32 * TILE_WIDTH;
	public static final int DISTANCE_OWNER = 5;

	// Sound effects
	// 2115 - Bonus Collected sound ID
	// 3147 - Bonus Available sound ID
	private static final int STATUE_SOUND_EFFECT = 2655;

	@Inject
	private Client client;

	@Inject
	private Notifier notifier;

	@Inject
	private VarlamoreHouseThievingOverlay thieving_overlay;

	@Inject
	private VarlamoreHouseThievingMinimapOverlay thieving_minimap_overlay;

	@Inject
	private VarlamoreHouseThievingConfig config;

	@Inject
	private OverlayManager overlay_manager;

	@Inject
	private NextUpOverlayPanel next_up_overlay;

	@Override
	protected void startUp() throws Exception {
		log.info("Starting Varlamore House Thieving");
		overlay_manager.add(thieving_overlay);
		overlay_manager.add(thieving_minimap_overlay);
		overlay_manager.add(next_up_overlay);
	}

	@Override
	protected void shutDown() throws Exception {
		log.info("Stopping Varlamore House Thieving!");
		overlay_manager.remove(thieving_overlay);
		overlay_manager.remove(thieving_minimap_overlay);
		overlay_manager.remove(next_up_overlay);
	}

	public boolean playerInActivity() {
		Player p = client.getLocalPlayer();
		WorldPoint wl = p.getWorldLocation();
		// Optimization to not run through renderings when not in the varlamore city
		if (wl.getRegionID() == 6448 || wl.getRegionID() == 6704) {
			return true;
		}
		return false;
	}

	private static final long NOTIFY_TIMEOUT = 10_000;
	private HashSet<Integer> NOTIFIED = new HashSet<>();
	private boolean distraction_alerted = false;
	private long last_notify = -1;
	private boolean done_stealing_notified = false;
	private long flick_threshold = 450;
	private long last_flick = 0;
	private boolean flick = false;
	private long distracted_citizens_started_at = -1;
	private long distracted_citizens_until = -1;
	private final Map<Integer, Actor> citizen_interaction_targets = new HashMap<>();
	private NPC distracted_citizen = null;

	private final void notify(Notification config, String message) {
		if (System.currentTimeMillis() - last_notify > NOTIFY_TIMEOUT) {
			notifier.notify(config, message);
			last_notify = System.currentTimeMillis();
		}
	}

	public List<NPC> getCachedNPCs() {
		WorldView wv = client.getTopLevelWorldView();
		return wv == null ? new ArrayList<NPC>()
				: wv.npcs()
						.stream()
						.collect(Collectors.toCollection(ArrayList::new));
	}

	public Scene getScene() {
		WorldView wv = client.getTopLevelWorldView();
		return wv == null ? null : wv.getScene();
	}

	public int getPlane() {
		return client.getTopLevelWorldView().getPlane();
	}

	private BufferedImage ICON = null;

	private void reloadIcon() {
		int icon_width = config.debugIconSize();
		ICON = new BufferedImage(icon_width, icon_width, BufferedImage.TYPE_INT_ARGB);
		String icon_name = config.useArrowIcon() ? "icon_arrow.png" : "icon.png";
		try (InputStream is = this.getClass().getClassLoader().getResourceAsStream(icon_name)) {
			BufferedImage icon = ImageIO.read(is);
			int w = icon.getWidth();
			double scale_x = ((double) icon_width) / w;
			int h = icon.getHeight();
			double scale_y = ((double) icon_width) / h;
			AffineTransform at = new AffineTransform();
			at.scale(scale_x, scale_y);
			AffineTransformOp scaleOp = new AffineTransformOp(at, AffineTransformOp.TYPE_BILINEAR);
			ICON = scaleOp.filter(icon, ICON);
		} catch (IOException e) {
			log.error("Failed to load varlamore thieving icon:", e);
		}
	}

	public BufferedImage icon() {
		if (ICON == null) {
			reloadIcon();
		}
		return ICON;
	}

	public boolean flick() {
		return flick || config.disableIconFlashing();
	}

	public boolean isWealthyCitizen(NPC npc) {
		return npc != null && VarlamoreHouseThievingPlugin.WEALTHY_CITIZEN_NAME.equals(npc.getName());
	}

	public boolean isDistractedCitizen(NPC npc) {
		return isDistractionWindowActive()
				&& npc != null
				&& npc == distracted_citizen
				&& isWealthyCitizen(npc);
	}

	private boolean isDistractionWindowActive() {
		return System.currentTimeMillis() <= distracted_citizens_until;
	}

	private boolean debugDistractionLogging() {
		return config != null && config.debugDistractedCitizenLogging();
	}

	private String describeActor(Actor actor) {
		if (actor == null) {
			return "null";
		}

		String description = actor.getClass().getSimpleName()
				+ "{name=" + actor.getName()
				+ ", combat=" + actor.getCombatLevel()
				+ ", interacting=" + actor.isInteracting()
				+ ", animation=" + actor.getAnimation()
				+ ", pose=" + actor.getPoseAnimation()
				+ ", graphic=" + actor.getGraphic()
				+ ", world=" + actor.getWorldLocation();

		if (actor instanceof NPC) {
			NPC npc = (NPC) actor;
			description += ", id=" + npc.getId()
					+ ", index=" + npc.getIndex();
		}

		return description + "}";
	}

	private String describeDistractionState() {
		long now = System.currentTimeMillis();
		return "selected=" + describeActor(distracted_citizen)
				+ ", started=" + distracted_citizens_started_at
				+ ", until=" + distracted_citizens_until
				+ ", remaining_ms=" + (distracted_citizens_until - now)
				+ ", active=" + isDistractionWindowActive();
	}

	private void logDistractionDebug(String event_type, String message) {
		if (!debugDistractionLogging()) {
			return;
		}

		log.info("[distracted-citizen] {} | {} | state={}", event_type, message, describeDistractionState());
	}

	private boolean shouldLogDistractionActorEvent(Actor actor) {
		if (!debugDistractionLogging() || actor == null) {
			return false;
		}

		if (getWealthyCitizen(actor) != null) {
			return true;
		}

		if (!(actor instanceof NPC) || !isNoncombatActor(actor)) {
			return false;
		}

		if (citizen_interaction_targets.containsValue(actor)) {
			return true;
		}

		Player player = client.getLocalPlayer();
		return player != null
				&& actor.getWorldLocation() != null
				&& actor.getWorldLocation().distanceTo2D(player.getWorldLocation()) <= 20;
	}

	private void logDistractionActorEvent(String event_type, Actor actor) {
		if (!shouldLogDistractionActorEvent(actor)) {
			return;
		}

		log.info("[distracted-citizen] {} | actor={} interactingTarget={} overheadText={} | state={}",
				event_type,
				describeActor(actor),
				describeActor(actor.isInteracting() ? actor.getInteracting() : null),
				actor.getOverheadText(),
				describeDistractionState());
	}

	private boolean hasDistractionTrackingState() {
		return distracted_citizens_started_at != -1
				|| distracted_citizens_until != -1
				|| distracted_citizen != null
				|| !citizen_interaction_targets.isEmpty()
				|| distraction_alerted;
	}

	private void trackDistractionWindow(NPC distracted_citizen, String event_type) {
		boolean window_active = isDistractionWindowActive();
		String previous_state = describeDistractionState();
		distracted_citizens_started_at = System.currentTimeMillis();
		distracted_citizens_until = distracted_citizens_started_at + DISTRACTED_CITIZEN_DURATION;
		if (distracted_citizen != null) {
			this.distracted_citizen = distracted_citizen;
		} else if (!window_active) {
			this.distracted_citizen = null;
		}
		distraction_alerted = false;
		if (shouldTrackDistractionInCurrentLocation()) {
			NextUpOverlayPanel.trackDistraction();
		}
		if (debugDistractionLogging()) {
			log.info("[distracted-citizen] {} | trackDistractionWindow selected={} windowWasActive={} previousState={} newState={}",
					event_type,
					describeActor(distracted_citizen),
					window_active,
					previous_state,
					describeDistractionState());
		}
	}

	private boolean shouldTrackDistractionInCurrentLocation() {
		Player player = client.getLocalPlayer();
		return config.enableDistractedOverlay()
				&& player != null
				&& ((config.inHouseShowDistraction() && Houses.inLaviniaHouse(player)) || !Houses.inHouse(player));
	}

	private void resetDistractionTracking() {
		if (debugDistractionLogging() && hasDistractionTrackingState()) {
			log.info("[distracted-citizen] Reset | clearing distraction tracking | stateBefore={}",
					describeDistractionState());
		}
		distracted_citizens_started_at = -1;
		distracted_citizens_until = -1;
		citizen_interaction_targets.clear();
		distracted_citizen = null;
		distraction_alerted = false;
	}

	private NPC getWealthyCitizen(Actor actor) {
		if (!(actor instanceof NPC)) {
			return null;
		}
		NPC npc = (NPC) actor;
		return isWealthyCitizen(npc) ? npc : null;
	}

	private boolean isNoncombatActor(Actor actor) {
		return actor != null && actor.getCombatLevel() == 0;
	}

	private boolean isLeo(Actor actor) {
		if (!(actor instanceof NPC)) {
			return false;
		}
		NPC npc = (NPC) actor;
		return npc.getId() == LEO_ID || LEO_NAME.equals(npc.getName());
	}

	private void observeWealthyCitizenAnimation(Actor actor) {
		NPC citizen = getWealthyCitizen(actor);
		if (citizen == null || (citizen.getAnimation() != WEALTHY_CITIZEN_DISTRACTION_ANIMATION
				&& citizen.getAnimation() != WEALTHY_CITIZEN_DISTRACTION_ALTERNATE_ANIMATION)) {
			return;
		}

		Actor interacting = citizen.isInteracting() ? citizen.getInteracting() : null;
		if (!isLeo(interacting)) {
			logDistractionDebug("AnimationChanged",
					"ignored wealthy citizen distraction animation without Leo target citizen=" + describeActor(citizen)
							+ " target=" + describeActor(interacting));
			return;
		}

		if (citizen == distracted_citizen && isDistractionWindowActive()) {
			return;
		}

		trackDistractionWindow(citizen, "AnimationChanged");
	}

	private void removeInteractingCitizen(int npc_index) {
		citizen_interaction_targets.remove(npc_index);
	}

	private void pruneInteractingCitizens(Set<Integer> interacting_citizens_seen) {
		Iterator<Map.Entry<Integer, Actor>> iterator = citizen_interaction_targets.entrySet().iterator();
		while (iterator.hasNext()) {
			Map.Entry<Integer, Actor> entry = iterator.next();
			if (interacting_citizens_seen.contains(entry.getKey())) {
				continue;
			}
			logDistractionDebug("GameTick scan",
					"prune missing citizen index=" + entry.getKey()
							+ " previousTarget=" + describeActor(entry.getValue()));
			iterator.remove();
		}
	}

	private void observeWealthyCitizenInteraction(NPC citizen, Actor interacting,
			Set<Integer> interacting_citizens_seen, String event_type, String direction,
			Actor source, Actor target) {
		if (citizen == null || !isNoncombatActor(interacting)) {
			return;
		}

		int npc_index = citizen.getIndex();
		interacting_citizens_seen.add(npc_index);
		Actor previous_interaction_target = citizen_interaction_targets.get(npc_index);
		boolean target_changed = previous_interaction_target != interacting;
		if (target_changed || !"GameTick scan".equals(event_type)
				|| (isDistractionWindowActive() && distracted_citizen == null)) {
			logDistractionDebug(event_type,
					"wealthy/noncombat interaction direction=" + direction
							+ " source=" + describeActor(source)
							+ " target=" + describeActor(target)
							+ " citizen=" + describeActor(citizen)
							+ " noncombat=" + describeActor(interacting)
							+ " previousTarget=" + describeActor(previous_interaction_target)
							+ " targetChanged=" + target_changed);
		}
		citizen_interaction_targets.put(npc_index, interacting);
	}

	private void observeInteraction(Actor source, Actor target, Set<Integer> interacting_citizens_seen, String event_type) {
		NPC source_citizen = getWealthyCitizen(source);
		if (source_citizen != null) {
			observeWealthyCitizenInteraction(source_citizen, target, interacting_citizens_seen, event_type,
					"wealthy-source", source, target);
			return;
		}

		if (isNoncombatActor(source)) {
			observeWealthyCitizenInteraction(getWealthyCitizen(target), source, interacting_citizens_seen, event_type,
					"wealthy-target", source, target);
		}
	}

	@Subscribe
	public void onClientTick(ClientTick event) {
		if (System.currentTimeMillis() - last_flick > flick_threshold) {
			last_flick = System.currentTimeMillis();
			flick = !flick;
		}
	}

	@Subscribe
	public void onGameTick(GameTick event) {
		// Optimization to not run through renderings when not in the varlamore city
		if (client.getGameState() != GameState.LOGGED_IN || !playerInActivity()) {
			resetDistractionTracking();
			return;
		}
		// ============================================
		// NPC HANDLING
		// ============================================
		boolean in_house_distract = config.inHouseShowDistraction() && Houses.inLaviniaHouse(client.getLocalPlayer());
		boolean in_house = Houses.inHouse(client.getLocalPlayer());
		Set<Integer> interacting_citizens_seen = new HashSet<>();
		for (NPC npc : getCachedNPCs()) {
			if (npc == null) {
				continue;
			}
			if (npc.getId() == VarlamoreHouseThievingPlugin.LAVINIA_ID
					|| npc.getId() == VarlamoreHouseThievingPlugin.CAIUS_ID
					|| npc.getId() == VarlamoreHouseThievingPlugin.VICTOR_ID) {
				// check position relative to the door
				House house = Houses.getHouse(npc.getId());
				if (house == null) {
					continue;
				}
				int dist = npc.getWorldLocation().distanceTo2D(house.door.getWorldLocation());
				if (config.notifyOnReturnHome().isEnabled()
						&& house.door.isLocked()
						&& house.contains(client.getLocalPlayer().getWorldLocation())
						&& dist < VarlamoreHouseThievingPlugin.DISTANCE_OWNER) {
					if (!NOTIFIED.contains(npc.getId())) {
						notify(config.notifyOnReturnHome(), "The owner is coming home! RUUUUUUNN!");
						NOTIFIED.add(npc.getId());
					}
				} else {
					NOTIFIED.remove(npc.getId());
				}
			}
			observeInteraction(npc, npc.isInteracting() ? npc.getInteracting() : null, interacting_citizens_seen,
					"GameTick scan");
		}
		pruneInteractingCitizens(interacting_citizens_seen);
		boolean found_distracted = isDistractionWindowActive() && distracted_citizen != null;
		// If we found a distracted citizen alert if needed
		if (found_distracted && !distraction_alerted) {
			// If player not in a house
			if (in_house_distract || !in_house) {
				if ((config.enableDistractedOverlay() || config.notifyOnDistracted().isEnabled())) {
					distraction_alerted = true;
					// Cancel notification IF player in house and config says to
					if (config.notifyOnDistracted().isEnabled()
							&& (!Houses.inHouse(client.getLocalPlayer()) || config.inHouseDistractionAlerting())) {
						notify(config.notifyOnDistracted(), "A Wealthy citizen is being distracted!");
					}
				}
			}
		} else if (!found_distracted) {
			distraction_alerted = false;
		}
		// ============================================
		// Can't spot anything else check
		// ============================================
		if (config.notifyOnEmptyContainer().isEnabled()) {
			// 15007745 = Full chatbox single text message widget ID
			Widget widget = client.getWidget(15007747);
			if (widget != null && widget.getText() != null
					&& widget.getText().toLowerCase().startsWith("you can't spot anything else worth taking")) {
				if (!done_stealing_notified) {
					done_stealing_notified = true;
					notify(config.notifyOnEmptyContainer(), "You can't spot anything else worth stealing");
				}
			} else {
				done_stealing_notified = false;
			}
		} else {
			done_stealing_notified = false;
		}

		// ============================================
		// Time threshold notifications
		// ============================================
		// Time since last distraction notification check
		long time_since_last_distraction = NextUpOverlayPanel.sinceDistraction();

		if (// If distraction overlay is enabled OR notifications on distracted is enabled
		(config.enableDistractedOverlay() || config.notifyOnDistracted().isEnabled())
				// If player configured to track distraction in house OR player is not in a
				// house at all
				&& (in_house_distract || !in_house)
				// If threshold is configured and has been met
				&& config.notifyOnTimeSinceDistraction() > 0
				&& config.notifyOnTimeSinceDistraction() == time_since_last_distraction) {
			String second_or_seconds = config.notifyOnTimeSinceDistraction() == 1 ? " second" : " seconds";
			notify(config.notifyOnDistracted(),
					"It has been " + time_since_last_distraction + second_or_seconds + " since the last distraction");
		}
	}

	@Subscribe
	public void onSoundEffectPlayed(SoundEffectPlayed sound) {
		int sound_id = sound.getSoundId();
		if (sound_id == VarlamoreHouseThievingPlugin.STATUE_SOUND_EFFECT
				&& config.disableStatueSoundEffect()
				&& Houses.inHouse(client.getLocalPlayer())) {
			sound.consume();
		}
	}

	@Subscribe
	public void onAnimationChanged(AnimationChanged animation_changed) {
		if (client.getGameState() != GameState.LOGGED_IN || client.getLocalPlayer() == null || !playerInActivity()) {
			return;
		}

		logDistractionActorEvent("AnimationChanged", animation_changed.getActor());
		observeWealthyCitizenAnimation(animation_changed.getActor());
	}

	@Subscribe
	public void onGraphicChanged(GraphicChanged graphic_changed) {
		if (client.getGameState() != GameState.LOGGED_IN || client.getLocalPlayer() == null || !playerInActivity()) {
			return;
		}

		logDistractionActorEvent("GraphicChanged", graphic_changed.getActor());
	}

	@Subscribe
	public void onNpcDespawned(NpcDespawned npc_despawned) {
		NPC npc = npc_despawned.getNpc();
		if (isWealthyCitizen(npc)) {
			logDistractionDebug("NpcDespawned",
					"wealthy citizen despawned npc=" + describeActor(npc)
							+ " wasSelected=" + (npc == distracted_citizen));
			removeInteractingCitizen(npc.getIndex());
			if (npc == distracted_citizen) {
				distracted_citizen = null;
				logDistractionDebug("NpcDespawned", "cleared selected distracted citizen");
			}
		}
	}

	@Subscribe
	public void onInteractingChanged(InteractingChanged interacting_changed) {
		if (client.getGameState() != GameState.LOGGED_IN || client.getLocalPlayer() == null || !playerInActivity()) {
			return;
		}

		observeInteraction(interacting_changed.getSource(), interacting_changed.getTarget(), new HashSet<>(),
				"InteractingChanged");
	}

	@Subscribe
	public void onChatMessage(ChatMessage chatMessage) {
		if (chatMessage.getType() == ChatMessageType.GAMEMESSAGE
				&& DISTRACTION_MESSAGE.equals(chatMessage.getMessage())) {
			logDistractionDebug("ChatMessage", "distraction message received");
			trackDistractionWindow(null, "ChatMessage");
		}
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event) {
		// Update whitelist when whitelist config changed
		if (event.getKey().equals("debugging_icon_size") ||
				event.getKey().equals("arrow_icon")) {
			reloadIcon();
		}
	}

	@Provides
	VarlamoreHouseThievingConfig provideConfig(ConfigManager configManager) {
		return configManager.getConfig(VarlamoreHouseThievingConfig.class);
	}
}
