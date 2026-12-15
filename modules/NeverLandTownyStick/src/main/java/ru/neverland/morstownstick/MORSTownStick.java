package ru.neverland.morstownstick;

import java.util.UUID;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import ru.neverland.morstownstick.command.AdminCommand;
import ru.neverland.morstownstick.command.StickCommand;
import ru.neverland.morstownstick.gui.ClaimMapMenu;
import ru.neverland.morstownstick.integration.TownyClaimAdapter;
import ru.neverland.morstownstick.integration.TownyFacade;
import ru.neverland.morstownstick.integration.TownCommandInterceptor;
import ru.neverland.morstownstick.listener.ClaimCommandListener;
import ru.neverland.morstownstick.listener.CraftProtectionListener;
import ru.neverland.morstownstick.listener.StickListener;
import ru.neverland.morstownstick.listener.TownBorderListener;
import ru.neverland.morstownstick.service.BorderCache;
import ru.neverland.morstownstick.service.ClaimService;
import ru.neverland.morstownstick.service.MessageService;
import ru.neverland.morstownstick.service.ParticleService;
import ru.neverland.morstownstick.service.SelectionService;
import ru.neverland.morstownstick.service.StickService;

public final class MORSTownStick extends JavaPlugin {
    private TownyFacade towny;
    private SelectionService selections;
    private BorderCache borders;
    private ParticleService particles;
    private ClaimService claims;
    private ClaimMapMenu claimMap;
    private TownCommandInterceptor commandInterceptor;

    @Override
    public void onEnable() { try (var suiteGuard1 = ru.neverland.core.SuiteState.guard()) {
        if (!ru.neverland.core.ModuleLifecycle.begin(this)) return;

        ru.neverland.morstownstick.util.LegacyDataMigrator.migrate(this, "MORSTownStick");
        saveDefaultConfig();

        MessageService messages = new MessageService(this);
        towny = new TownyFacade();
        selections = new SelectionService(this);
        StickService sticks = new StickService(this);
        borders = new BorderCache(this, towny);
        TownyClaimAdapter claimAdapter;
        try {
            claimAdapter = new TownyClaimAdapter(this);
        } catch (IllegalStateException exception) {
            getLogger().severe("Несовместимая версия Towny: " + exception.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        claims = new ClaimService(this, towny, claimAdapter, selections, messages, borders);
        ru.neverland.core.ModuleShutdown.register(this,claims::prepareClose);
        particles = new ParticleService(this, selections, towny, borders);

        claimMap = new ClaimMapMenu(this, towny, claims);
        StickCommand stickCommand = new StickCommand(towny, sticks, selections, messages, claims, claimMap);
        if (!towny.registerStickCommand(stickCommand)) {
            getLogger().severe("Не удалось зарегистрировать /t stick: команда уже занята другим аддоном.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        PluginCommand admin = getCommand("townystick");
        if (admin == null) throw new IllegalStateException("Command townstick is missing from plugin.yml");
        admin.setExecutor(new AdminCommand(this, messages, sticks));

        PluginManager manager = getServer().getPluginManager();
        manager.registerEvents(claimMap, this);
        manager.registerEvents(new StickListener(this, towny, sticks, selections, claims, messages), this);
        commandInterceptor = new TownCommandInterceptor(this, selections, claims, stickCommand);
        if (!commandInterceptor.install()) {
            getLogger().warning("Прямая обёртка /town недоступна; используется резервный перехват команды.");
            manager.registerEvents(new ClaimCommandListener(selections, claims), this);
        }
        manager.registerEvents(new CraftProtectionListener(sticks), this);
        manager.registerEvents(new TownBorderListener(borders), this);
        particles.start();
        getLogger().info("NeverLandTownyStick "+getDescription().getVersion()+" включён: выбор участков и согласуемые планы расширения.");
    } }

    public void reloadPlugin() { try (var suiteGuard2 = ru.neverland.core.SuiteState.guard()) {
        reloadConfig();
        borders.clear();
        particles.start();
    } }

    public ClaimService claims(){return claims;}

    public String uiClaimMapReason(Player player, UUID town, UUID world) {
        return claimMap.uiReason(player, town, world);
    }

    public void uiOpenClaimMap(Player player, UUID town, UUID world, int x, int z) {
        claimMap.openFromUi(player, town, world, x, z);
    }

    @Override
    public void onDisable() { try {try (var suiteGuard3 = ru.neverland.core.SuiteState.guard()) {
        if (!ru.neverland.core.ModuleLifecycle.end(this)) return;

        if (commandInterceptor != null) commandInterceptor.uninstall();
        if (claimMap != null) claimMap.stop();
        if (particles != null) particles.stop();
        if (claims != null) claims.shutdown();
        if (selections != null) selections.clearAll();
        if (towny != null) towny.unregisterStickCommand();
    }}finally{try{if(claims!=null)claims.awaitClosed();}catch(Exception error){getLogger().log(java.util.logging.Level.SEVERE,"Планы ещё сохраняются; незавершённые присоединения требуют сверки",error);}finally{ru.neverland.core.ModuleShutdown.remove(this);}} }
}
