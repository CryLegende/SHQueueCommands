<div align="center">

<img src="assets/logo.png" alt="SkyHand" width="140">

# SHQueueCommands

*Met en file d'attente les commandes pour les joueurs hors ligne.*

<img src="https://img.shields.io/badge/Paper-26.3-f2a900?style=for-the-badge" alt="Paper 26.3"> <img src="https://img.shields.io/badge/Java-25-e76f00?style=for-the-badge" alt="Java 25"> <img src="https://img.shields.io/badge/SkyHand-Opale-3aa655?style=for-the-badge" alt="SkyHand Opale">

</div>

---

> **Archivé.** Ce plugin n'est plus installé : ses commandes, ses réglages et ses données vivent dans [SHCommands](https://github.com/CryLegende/SHCommands) depuis la version 1.10.0.

## Présentation

Met en file d'attente les commandes pour les joueurs hors ligne.

Les commandes en file depuis plus de `purge-after-days` jours (90 par défaut) sont supprimées sans être exécutées. La purge tourne au démarrage, toutes les heures et à `/shqueuecommands reload`.

Utilisé sur : **Opale**.

## Dépendances

- Aucune.

## Commandes

| Commande | Alias | Description | Permission |
|---|---|---|---|
| `/shqueuecommands queue <joueur> <commande>` | `/queuecommand`, `/qc`, `/shqc`, `/shqueuecommand` | Exécute la commande tout de suite si le joueur est en ligne, sinon la met en file. Depuis la console, seules les erreurs sont affichées (les autres plugins l'appellent à chaque récompense) ; la console note une ligne par joueur dont la file est exécutée à sa connexion. | `shqueuecommands.execute` |
| `/shqueuecommands reload` | idem | Recharge `config.yml` et `messages.yml`, puis purge la file. Un fichier illisible annule le rechargement : l'ancienne configuration reste active et le fichier fautif est indiqué. | `shqueuecommands.admin.reload` |
| `/shqueuecommands list [joueur]` | idem | Commandes en attente : le total et les files les plus longues, ou celles d'un joueur. | `shqueuecommands.admin.list` |
| `/shqueuecommands clear <joueur>` | idem | Retire les commandes en attente d'un joueur. | `shqueuecommands.admin.clear` |

## Permissions

| Permission | Description | Par défaut |
|---|---|---|
| `shqueuecommands.execute` | Permet d'utiliser la commande pour mettre en file d'attente les commandes. | `op` |
| `shqueuecommands.admin` | Reload, list et clear (parent des trois suivantes, ne contient pas `shqueuecommands.execute`). | `op` |
| `shqueuecommands.admin.reload` | Recharger `config.yml` et `messages.yml`. | `op` |
| `shqueuecommands.admin.list` | Consulter les commandes en attente. | `op` |
| `shqueuecommands.admin.clear` | Retirer les commandes en attente d'un joueur. | `op` |

## Configuration

Fichiers par défaut, avec des valeurs d'exemple. Cliquez sur un fichier pour l'ouvrir :

<pre>
plugins/SHQueueCommands/
├── <a href="src/main/resources/config.yml">config.yml</a>
└── <a href="src/main/resources/messages.yml">messages.yml</a>
</pre>

## Compilation

Java 25 et Maven :

```bash
mvn clean package
```

Le jar est généré dans `target/`.

---

<div align="center">

<sub>Développé par <b>Cry_Legende</b> pour le serveur <b>SkyHand</b> · Tous droits réservés</sub>

</div>
