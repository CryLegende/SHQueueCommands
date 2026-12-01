package org.Cry_Legende.sHQueueCommands;

import org.Cry_Legende.sHQueueCommands.network.NetBus;
import org.Cry_Legende.sHQueueCommands.network.ShNetworkBus;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.stream.Collectors;

public class SHQueueCommands extends JavaPlugin {

    // Intervalle entre deux passages de la purge des commandes trop anciennes (1 heure)
    private static final long PURGE_INTERVAL_TICKS = 20L * 60L * 60L;

    private final Map<UUID, List<QueuedCommand>> queuedCommands = new ConcurrentHashMap<>();
    private File queuedCommandsFile;
    private FileConfiguration queuedCommandsConfig;
    private FileConfiguration messages;
    // config.yml lu par ConfigFiles (valeurs du jar pour les options absentes)
    private YamlConfiguration config;
    private String prefix = ""; // Stocke le préfixe une fois chargé
    // Section reseau au démarrage, pour signaler un reload qui change ce qui demande un redémarrage
    private Map<String, Object> networkSettings = Map.of();

    // Sauvegardes : chaque instantané est numéroté pour qu'une écriture asynchrone plus ancienne n'écrase jamais une plus récente
    private final Object saveLock = new Object();
    private final AtomicLong saveCounter = new AtomicLong();
    private long lastWrittenVersion = 0L;
    // Vrai entre une demande de sauvegarde et le tick qui l'exécute (lu et écrit sur le thread principal)
    private boolean saveScheduled = false;
    // Mode réseau (SHNetwork présent) : file commune en MariaDB ; null sur un serveur seul
    private NetworkQueue network;

    @Override
    public void onEnable() {
        loadConfigValues(); // Charger le préfixe

        setupQueuedCommandsFile();
        loadQueuedCommandsFromFile();

        if (networkWanted()) {
            // Sur le réseau, la file ne retombe jamais sur queued_commands.yml : sur un serveur copié d'un autre, ce fichier
            // contient des commandes déjà données ailleurs.
            if (!enableNetwork()) {
                getServer().getPluginManager().disablePlugin(this);
                return;
            }
            registerCommandsAndListeners();
            return;
        }

        // Purge au démarrage puis toutes les heures : un serveur qui ne redémarre presque jamais doit purger aussi
        purgeExpiredCommands();
        getServer().getScheduler().runTaskTimer(this, this::purgeExpiredCommands, PURGE_INTERVAL_TICKS, PURGE_INTERVAL_TICKS);

        registerCommandsAndListeners();
    }

    private void registerCommandsAndListeners() {
        QueueCommandExecutor commandExecutor = new QueueCommandExecutor(this);
        getCommand("shqueuecommands").setExecutor(commandExecutor);
        getCommand("shqueuecommands").setTabCompleter(commandExecutor);

        getServer().getPluginManager().registerEvents(new PlayerJoinListener(this), this);
    }

    @Override
    public void onDisable() {
        if (network != null) {
            network.disable();
            network = null;
            return;
        }
        saveQueuedCommandsToFile();
    }

    /** Mode réseau voulu : SHNetwork chargé et reseau.actif vrai (par défaut). */
    private boolean networkWanted() {
        return config.getBoolean("reseau.actif", true) && getServer().getPluginManager().isPluginEnabled("SHNetwork");
    }

    /**
     * Mode réseau : file commune en MariaDB. La file queued_commands.yml de ce serveur y est reprise une seule fois
     * pour tout le réseau (premier serveur démarré), puis chaque serveur met la sienne de côté.
     */
    private boolean enableNetwork() {
        QueueStore store = null;
        try {
            NetBus bus = ShNetworkBus.open();
            store = new QueueStore(config.getString("reseau.base-de-donnees.url", ""),
                config.getString("reseau.base-de-donnees.utilisateur", ""),
                config.getString("reseau.base-de-donnees.mot-de-passe", ""),
                Math.max(500, config.getInt("reseau.base-de-donnees.delai-ms", 3000)));
            store.createTables();
            int imported = store.importOnce(snapshotQueue(), bus.serverName());
            if (imported >= 0) {
                getLogger().info("File queued_commands.yml reprise dans la file commune : " + imported + " commande(s).");
            }
            retireYaml();
            queuedCommands.clear();
            NetworkQueue queue = new NetworkQueue(this, bus, store, config.getString("reseau.canal", "shqueuecommands"),
                config.getString("reseau.table-premieres-connexions", "Global.sh_track_firstseen"));
            queue.enable();
            this.network = queue;
            getLogger().info("SHNetwork détecté : file commune à tout le réseau (MariaDB).");
            return true;
        } catch (Exception | LinkageError e) {
            if (store != null) {
                store.close();
            }
            getLogger().log(Level.SEVERE, "Mode réseau impossible (SHNetwork ou base injoignable) : SHQueueCommands désactivé sur ce serveur.", e);
            return false;
        }
    }

    /** queued_commands.yml mis de côté une fois la file commune en place : il ne sera plus jamais relu. */
    private void retireYaml() {
        if (queuedCommandsFile == null || !queuedCommandsFile.isFile()) {
            return;
        }
        File target = new File(queuedCommandsFile.getParentFile(), queuedCommandsFile.getName() + ".avant-reseau");
        if (target.exists()) {
            target = new File(queuedCommandsFile.getParentFile(), queuedCommandsFile.getName() + ".avant-reseau-" + System.currentTimeMillis());
        }
        if (queuedCommandsFile.renameTo(target)) {
            getLogger().info("queued_commands.yml mis de côté : " + target.getName());
        } else {
            getLogger().warning("queued_commands.yml non renommé : à mettre de côté à la main avant tout retour sans SHNetwork.");
        }
    }

    /** Mode réseau, ou null sur un serveur seul. */
    NetworkQueue network() {
        return network;
    }

    // Lit config.yml et messages.yml au démarrage. Un messages.yml illisible n'empêche pas le démarrage : les textes
    // du jar servent jusqu'au prochain reload.
    public void loadConfigValues() {
        try {
            config = ConfigFiles.read(this, "config.yml");
        } catch (ConfigFiles.ReadError e) {
            getLogger().severe(e.file() + " illisible, valeurs du jar utilisées : " + e.detail());
            config = ConfigFiles.bundled(this, "config.yml");
        }
        try {
            applyMessages(ConfigFiles.read(this, "messages.yml"));
        } catch (ConfigFiles.ReadError e) {
            getLogger().severe(e.file() + " illisible, textes du jar utilisés : " + e.detail());
            applyMessages(ConfigFiles.bundled(this, "messages.yml"));
        }
        networkSettings = networkSettingsNow();
    }

    private void applyMessages(YamlConfiguration loaded) {
        this.messages = loaded;
        this.prefix = ChatColor.translateAlternateColorCodes('&', messages.getString("prefix", "&8[&6SHQC&8] &r"));
    }

    // La section reseau (mode, base, canal) n'est lue qu'au démarrage : valeurs prises à ce moment-là
    private Map<String, Object> networkSettingsNow() {
        ConfigurationSection section = config.getConfigurationSection("reseau");
        return section == null ? Map.of() : section.getValues(true);
    }

    /**
     * /shqueuecommands reload. config.yml et messages.yml sont lus avant tout remplacement : si l'un est illisible,
     * l'ancienne configuration reste active. queued_commands.yml et la base ne sont pas touchés.
     */
    public void reloadFiles(CommandSender sender) {
        YamlConfiguration loadedConfig;
        YamlConfiguration loadedMessages;
        try {
            loadedConfig = ConfigFiles.read(this, "config.yml");
            loadedMessages = ConfigFiles.read(this, "messages.yml");
        } catch (ConfigFiles.ReadError e) {
            getLogger().severe("Reload annulé, " + e.file() + " illisible : " + e.detail());
            sendMessage(sender, getMessage("config-reload-error"));
            sendMessage(sender, getMessage("config-reload-detail", "%file%", e.file(), "%error%", e.detail()));
            return;
        }
        config = loadedConfig;
        applyMessages(loadedMessages);
        purgeExpiredCommands(); // Applique tout de suite un délai de purge modifié
        sendMessage(sender, getMessage("config-reloaded"));
        if (!networkSettings.equals(networkSettingsNow())) {
            sendMessage(sender, getMessage("config-reload-restart"));
        }
    }


    /**
     * Obtient un message formaté depuis messages.yml.
     * Si le message configuré (sans le préfixe) est vide ou ne contient que des espaces,
     * une chaîne vide est retournée, ce qui n'enverra rien via sender.sendMessage("").
     *
     * @param key          La clé du message dans messages.yml.
     * @param replacements Les paires de remplacement (ex: "%player%", playerName).
     * @return Le message formaté, ou une chaîne vide si le message est configuré comme vide.
     */
    public String getMessage(String key, String... replacements) {
        String messageContent = messages.getString(key);

        if (messageContent == null) {
            // Le message n'existe pas du tout dans messages.yml, on utilise un message d'erreur par défaut
            // et on ajoute le préfixe car c'est un message d'erreur du plugin.
            messageContent = "&cMessage non trouvé dans messages.yml: " + key;
            // Appliquer les remplacements même pour le message d'erreur par défaut
            for (int i = 0; i < replacements.length; i += 2) {
                if (i + 1 < replacements.length) {
                    messageContent = messageContent.replace(replacements[i], replacements[i + 1]);
                }
            }
            return this.prefix + ChatColor.translateAlternateColorCodes('&', messageContent);
        }

        // Vérifier si le message configuré est vide ou ne contient que des espaces
        if (messageContent.trim().isEmpty()) {
            return ""; // Retourne une chaîne vide, player.sendMessage("") ne fait rien.
        }

        // Appliquer les remplacements au contenu du message
        for (int i = 0; i < replacements.length; i += 2) {
            if (i + 1 < replacements.length) {
                messageContent = messageContent.replace(replacements[i], replacements[i + 1]);
            }
        }

        // Ajouter le préfixe et traduire les codes couleurs
        return this.prefix + ChatColor.translateAlternateColorCodes('&', messageContent);
    }


    /**
     * Envoie un message ; un message vide dans la config est désactivé (pas de ligne blanche dans le chat).
     */
    public void sendMessage(CommandSender target, String message) {
        if (message != null && !message.isEmpty()) {
            target.sendMessage(message);
        }
    }

    /**
     * Compte rendu d'une commande réussie : pas envoyé à la console, d'où partent les commandes des autres plugins
     * (site, votes, menus) à chaque récompense. Les erreurs passent toujours par sendMessage.
     */
    public void sendResult(CommandSender target, String message) {
        if (target instanceof ConsoleCommandSender || target instanceof RemoteConsoleCommandSender) {
            return;
        }
        sendMessage(target, message);
    }

    /** Une ligne par connexion qui a vidé une file, pour retrouver quand un joueur a reçu ses commandes. */
    public void logExecuted(Player player, int count) {
        if (count > 0) {
            getLogger().info(player.getName() + " : " + count + " commande(s) en attente exécutée(s).");
        }
    }

    /** Lignes affichées au plus par /shqueuecommands list. */
    public int getListLines() {
        return Math.max(1, config.getInt("list-lines", 10));
    }

    /** Texte brut de messages.yml (sans préfixe ni couleurs), variables remplacées ; vide si absent. */
    public String getRawMessage(String key, String... replacements) {
        String text = messages.getString(key);
        if (text == null) {
            return "";
        }
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            text = text.replace(replacements[i], replacements[i + 1]);
        }
        return text;
    }

    public long getExecutionDelayTicks() {
        return config.getLong("execution-delay-ticks", 40L);
    }

    // Durée de conservation d'une commande en file, en jours ; 0 ou moins désactive la purge
    public long getPurgeAfterDays() {
        return config.getLong("purge-after-days", 90L);
    }

    public void addCommandToQueue(UUID playerUUID, String command) {
        queuedCommands.computeIfAbsent(playerUUID, k -> new ArrayList<>()).add(new QueuedCommand(command, System.currentTimeMillis()));
        // saveQueuedCommandsToFile(); // Décommenter pour une sauvegarde plus fréquente et immédiate
    }

    public List<String> getAndClearCommands(UUID playerUUID) {
        List<QueuedCommand> removed = queuedCommands.remove(playerUUID);
        if (removed == null) {
            return null;
        }
        return removed.stream().map(QueuedCommand::command).collect(Collectors.toList());
    }

    public Map<UUID, List<QueuedCommand>> getQueuedCommandsMap() {
        return queuedCommands;
    }

    /**
     * Supprime de la file les commandes en attente depuis plus de purge-after-days jours.
     * Les joueurs connectés sont ignorés : leurs commandes sont en cours d'exécution.
     *
     * @return Le nombre de commandes supprimées.
     */
    public int purgeExpiredCommands() {
        long days = getPurgeAfterDays();
        if (days <= 0) {
            return 0;
        }
        long limit = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days);
        int purgedTotal = 0;

        Iterator<Map.Entry<UUID, List<QueuedCommand>>> players = queuedCommands.entrySet().iterator();
        while (players.hasNext()) {
            Map.Entry<UUID, List<QueuedCommand>> entry = players.next();
            if (Bukkit.getPlayer(entry.getKey()) != null) {
                continue;
            }
            List<QueuedCommand> commands = entry.getValue();
            int before = commands.size();
            commands.removeIf(queued -> queued.queuedAt() < limit);
            int purged = before - commands.size();
            if (purged > 0) {
                purgedTotal += purged;
                String name = Bukkit.getOfflinePlayer(entry.getKey()).getName();
                getLogger().info(purged + " commande(s) en file depuis plus de " + days + " jours purgée(s) pour "
                    + (name != null ? name : entry.getKey().toString()));
            }
            if (commands.isEmpty()) {
                players.remove();
            }
        }

        if (purgedTotal > 0) {
            saveQueuedCommandsToFile();
        }
        return purgedTotal;
    }

    private void setupQueuedCommandsFile() {
        queuedCommandsFile = new File(getDataFolder(), "queued_commands.yml");
        if (!queuedCommandsFile.exists()) {
            try {
                if (queuedCommandsFile.getParentFile() != null) {
                    queuedCommandsFile.getParentFile().mkdirs();
                }
                queuedCommandsFile.createNewFile();
            } catch (IOException e) {
                getLogger().severe("Impossible de créer le fichier queued_commands.yml: " + e.getMessage());
            }
        }
        queuedCommandsConfig = YamlConfiguration.loadConfiguration(queuedCommandsFile);
    }

    private void loadQueuedCommandsFromFile() {
        queuedCommands.clear();
        long now = System.currentTimeMillis();
        int undated = 0;
        ConfigurationSection commandsSection = queuedCommandsConfig.getConfigurationSection("commands");
        if (commandsSection != null) {
            for (String uuidString : commandsSection.getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(uuidString);
                    List<QueuedCommand> commands = new ArrayList<>();
                    List<?> raw = commandsSection.getList(uuidString);
                    if (raw != null) {
                        for (Object element : raw) {
                            if (element instanceof Map<?, ?> map) {
                                Object command = map.get("command");
                                if (command == null) {
                                    continue;
                                }
                                Object queuedAt = map.get("queued-at");
                                if (queuedAt instanceof Number number) {
                                    commands.add(new QueuedCommand(command.toString(), number.longValue()));
                                } else {
                                    commands.add(new QueuedCommand(command.toString(), now));
                                    undated++;
                                }
                            } else if (element != null) {
                                // Ancien format : simple chaîne sans date, le délai de purge démarre au chargement
                                commands.add(new QueuedCommand(element.toString(), now));
                                undated++;
                            }
                        }
                    }
                    if (!commands.isEmpty()) {
                        queuedCommands.put(uuid, commands);
                    }
                } catch (IllegalArgumentException e) {
                    getLogger().warning("UUID invalide trouvé dans queued_commands.yml: " + uuidString);
                }
            }
        }
        getLogger().info(queuedCommands.values().stream().mapToInt(List::size).sum() + " commande(s) en attente chargées pour " + queuedCommands.size() + " joueur(s).");
        if (undated > 0) {
            // Écrit tout de suite les dates : sans cela, un arrêt brutal les ferait repartir de zéro au prochain chargement
            getLogger().info(undated + " commande(s) sans date : elles sont datées d'aujourd'hui pour la purge.");
            saveQueuedCommandsToFile();
        }
    }

    /**
     * Demande une sauvegarde de la file. Les demandes d'un même tick (un vote envoie plusieurs commandes d'un coup)
     * sont regroupées en une seule sauvegarde au tick suivant. Seule la copie de la file se fait sur le thread
     * principal : la conversion en YAML et l'écriture du fichier se font en asynchrone.
     */
    public void saveQueuedCommandsToFile() {
        if (network != null) {
            return; // mode réseau : la file est en base, queued_commands.yml n'est plus écrit
        }
        if (!isEnabled()) {
            saveQueuedCommandsNow();
            return;
        }
        if (saveScheduled) {
            return;
        }
        saveScheduled = true;
        getServer().getScheduler().runTask(this, () -> {
            saveScheduled = false;
            if (network != null) {
                return;
            }
            final Map<UUID, List<QueuedCommand>> snapshot = snapshotQueue();
            final long version = saveCounter.incrementAndGet();
            getServer().getScheduler().runTaskAsynchronously(this, () -> writeQueuedCommands(toYaml(snapshot), version));
        });
    }

    /**
     * Sauvegarde immédiate et synchrone, utilisée à l'arrêt du plugin quand le scheduler n'accepte plus de tâche.
     */
    private void saveQueuedCommandsNow() {
        saveScheduled = false;
        writeQueuedCommands(toYaml(snapshotQueue()), saveCounter.incrementAndGet());
    }

    // Copie de la file sur le thread principal : les listes ne sont modifiées que depuis ce thread
    private Map<UUID, List<QueuedCommand>> snapshotQueue() {
        Map<UUID, List<QueuedCommand>> snapshot = new LinkedHashMap<>();
        for (Map.Entry<UUID, List<QueuedCommand>> entry : queuedCommands.entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                snapshot.put(entry.getKey(), List.copyOf(entry.getValue()));
            }
        }
        return snapshot;
    }

    private static String toYaml(Map<UUID, List<QueuedCommand>> snapshot) {
        FileConfiguration newConfig = new YamlConfiguration();
        ConfigurationSection commandsSection = newConfig.createSection("commands");
        for (Map.Entry<UUID, List<QueuedCommand>> entry : snapshot.entrySet()) {
            List<Map<String, Object>> serialized = new ArrayList<>(entry.getValue().size());
            for (QueuedCommand queued : entry.getValue()) {
                Map<String, Object> fields = new LinkedHashMap<>();
                fields.put("command", queued.command());
                fields.put("queued-at", queued.queuedAt());
                serialized.add(fields);
            }
            commandsSection.set(entry.getKey().toString(), serialized);
        }
        return newConfig.saveToString();
    }

    private void writeQueuedCommands(String data, long version) {
        synchronized (saveLock) {
            if (version < lastWrittenVersion) {
                return; // Un instantané plus récent est déjà sur le disque
            }
            try {
                // Écriture dans un fichier temporaire puis remplacement : un crash en cours d'écriture ne tronque pas la file
                File tmp = new File(queuedCommandsFile.getParentFile(), queuedCommandsFile.getName() + ".tmp");
                Files.writeString(tmp.toPath(), data, StandardCharsets.UTF_8);
                try {
                    Files.move(tmp.toPath(), queuedCommandsFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp.toPath(), queuedCommandsFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                lastWrittenVersion = version;
            } catch (IOException e) {
                getLogger().severe("Impossible de sauvegarder les commandes en attente: " + e.getMessage());
            }
        }
    }

    /**
     * Résout un joueur par son nom sans requête réseau. Le réseau identifie les joueurs par leur UUID hors ligne
     * (md5 de "OfflinePlayer:<nom>") : Bukkit.getOfflinePlayer(String) interroge Mojang sur le thread principal
     * et renvoie l'UUID premium des comptes originaux.
     */
    public OfflinePlayer getOfflinePlayerByName(String playerName) {
        Player onlinePlayer = Bukkit.getPlayerExact(playerName);
        if (onlinePlayer != null) {
            return onlinePlayer;
        }
        // Le cache de noms rétablit la casse exacte, qui change l'UUID hors ligne
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(playerName);
        String exactName = cached != null && cached.getName() != null ? cached.getName() : playerName;
        return Bukkit.getOfflinePlayer(UUID.nameUUIDFromBytes(("OfflinePlayer:" + exactName).getBytes(StandardCharsets.UTF_8)));
    }

    public void executeCommandAsConsole(String command, Player playerContext) {
        String processedCommand = command;
        if (playerContext != null) {
            processedCommand = processedCommand.replace("%player%", playerContext.getName())
                .replace("%uuid%", playerContext.getUniqueId().toString());
        } else {
            processedCommand = processedCommand.replace("%player%", "UNKNOWN_PLAYER")
                .replace("%uuid%", "UNKNOWN_UUID");
        }

        if (processedCommand.startsWith("/")) {
            processedCommand = processedCommand.substring(1);
        }

        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), processedCommand);
    }
}
