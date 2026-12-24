# Aide de HachiNeo

HachiNeo exécute **Antigravity CLI (agy)** sur votre téléphone, lui fournit une interface graphique et intègre une chaîne d’outils de développement complète. L’assistant peut lire et écrire des fichiers, exécuter des commandes et démarrer des serveurs locaux, comme dans un terminal sur un ordinateur.

## Premiers pas

1. **Installez la boîte à outils** : au premier lancement, cochez les modules souhaités. La sélection par défaut occupe environ 330 Mo et le téléchargement reprend en cas d’interruption.
2. **Connectez-vous ou ajoutez une clé** : autorisez une fois l’accès à votre compte Antigravity dans le navigateur, ou renseignez une clé API Gemini ou un point de terminaison personnalisé compatible avec Gemini.
3. **Démarrez une conversation** : appuyez sur ＋ dans la barre supérieure ou sur Nouvelle conversation dans le panneau latéral.
4. **Confiez une tâche à l’assistant** : il vous demande votre accord avant de modifier des fichiers ou d’exécuter des commandes. Vous pouvez changer le mode d’autorisation sous la zone de saisie.

## L’écran

À droite de la barre supérieure, seul ⋯ s’affiche normalement. Appuyez dessus pour faire apparaître à sa gauche les raccourcis que vous utilisez le plus. Appuyez de nouveau sur le bouton, devenu ›, pour les masquer. L’application mémorise votre choix.

| Bouton | Fonction |
|---|---|
| 📁 | Fichiers : parcourir, modifier et prévisualiser les fichiers de l’espace de travail |
| >_ | Terminal : accéder à la même chaîne d’outils que l’assistant |
| 🌐 | Navigateur : ouvrir les serveurs locaux et les liens des réponses ; s’ancre à droite sur une tablette |
| ‹› | Palette de commandes : commandes avec barre oblique, compétences et actions courantes |
| ＋ | Nouvelle conversation |
| ⋯ | Afficher ou masquer les boutons ci-dessus |

Le bouton de menu en haut à gauche ouvre le panneau latéral. En haut se trouvent les rubriques Conversations, Projets et Tâches planifiées, ainsi que les rubriques Extensions, Capacités, Utilisation et Aide sous Plus. Les conversations récentes sont au milieu. En bas, la ligne du compte ouvre les Paramètres.

La fine barre de progression au bas de la barre supérieure indique **l’utilisation du contexte** : plus elle s’étend vers la droite, plus le contexte est rempli. Dans la seconde moitié du sous-titre, un résumé indique l’utilisation du contexte et le quota du fournisseur actuel : la part du quota utilisée si vous êtes connecté avec un abonnement, ou le total de jetons utilisés aujourd’hui pour les fournisseurs accessibles par clé API. Si un point de terminaison n’indique pas la taille de sa fenêtre de contexte, renseignez **Fenêtre de contexte** pour le point de terminaison personnalisé compatible avec Gemini, sous **Fournisseur et modèle** dans les Paramètres. Le repère de compactage et l’échelle s’ajustent à cette valeur. Sans valeur, le résumé affiche « capacité inconnue ». Appuyez sur le résumé du contexte et du quota dans le sous-titre, ou sur la fine barre, pour voir les détails. Les quotas et la consommation de jetons de chaque fournisseur, ainsi que les rappels de quota faible, se trouvent sous **Quota et dépenses**, en haut de la page Utilisation. Dans la zone de saisie, le bouton ＋ permet de joindre des fichiers et d’accéder aux actions courantes. La ligne en dessous affiche le modèle, l’effort de raisonnement et le mode d’autorisation ; appuyez sur l’un d’eux pour le modifier. Le sélecteur de modèles ne répertorie que les fournisseurs que vous pouvez utiliser : un compte avec abonnement n’y apparaît pas tant que vous n’êtes pas connecté. Pour masquer un fournisseur déjà configuré, sélectionnez-le sous **Fournisseur et modèle** dans les Paramètres et désactivez **Afficher dans le sélecteur de modèles**. Ses réglages sont conservés et le fournisseur en cours d’utilisation reste toujours affiché.

## Personnalisation

- **Apparence** : Paramètres → Général → Apparence propose quatre styles, Native, Qiusuo, Zhuyue et Material, chacun en version claire et sombre. Material reprend les couleurs de votre fond d’écran (Material You).
- **Couleur d’accentuation** : Paramètres → Général → Couleur d’accentuation propose huit couleurs prédéfinies ou une couleur de votre choix. Elle s’adapte à l’apparence actuelle pour rester lisible en mode clair comme en mode sombre.
- **Boutons sous les messages** : dans Paramètres → Général, appuyez sur les boutons que vous n’utilisez pas, par exemple Ajouter aux favoris ou Renvoyer, pour les masquer. Vos messages et les réponses de l’assistant se règlent séparément.
- **Boutons de la barre supérieure** : dans Paramètres → Général → Boutons de la barre supérieure, chaque bouton peut être Épinglé (toujours visible, sans avoir à appuyer sur ⋯), Dans ⋯ ou Masqué. Maintenez la poignée à gauche et faites-la glisser pour modifier l’ordre. Rétablir les valeurs par défaut remet tout en place.
- **Polices** : l’interface et les réponses peuvent utiliser des polices différentes. Dans Paramètres → Général → Polices importées, importez un fichier ttf / otf / woff / woff2, puis choisissez-le avec Personnalisée… sur la ligne voulue. Les caractères absents de la police, par exemple des caractères chinois dans une police latine, s’affichent avec les polices intégrées. Le code et le terminal utilisent toujours la police à chasse fixe intégrée.
- **Invites enregistrées** : enregistrez les invites longues que vous envoyez souvent et sélectionnez-les en saisissant / dans la zone de saisie ; voir Extensions ci-dessous.
- **Raccourcis du panneau latéral** : choisissez Personnaliser les éléments épinglés… au bas de la rubrique Plus du panneau latéral.

Ces choix sont stockés dans les données propres à l’application : vider le cache de WebView ne les efface pas.

## Conversations

- **La touche Entrée envoie le message.** Si l’assistant est occupé, le message est mis en file d’attente. Le bouton ⚡ permet d’intervenir dans le tour en cours sans l’arrêter.
- `/` ouvre les commandes avec barre oblique et `@` permet de référencer un fichier. Dans une autre application, utilisez Partager → HachiNeo pour joindre directement des fichiers.
- La première ligne du menu ＋ à côté de la zone de saisie propose : Joindre un fichier, Prendre une photo, Capture d’écran et Parcourir les fichiers. Les photos sont redimensionnées à 2048 px sur le côté le plus long avant d’être jointes. **Appuyez longuement sur Capture d’écran pour déclencher la capture au bout de 5 secondes** : passez entre-temps à l’application à capturer, puis vous serez ramené à HachiNeo.
- Les appels d’outils sont regroupés sur une seule ligne, par exemple « 3 étapes · terminées ». Appuyez dessus pour afficher chaque étape. Les étapes qui nécessitent votre intervention ou qui ont échoué se déplient automatiquement.
- **Sous-agents** : une carte leur est consacrée sous les étapes qui les ont lancés. Chaque ligne indique l’état du sous-agent, son nombre d’étapes et son activité ; appuyez sur une ligne pour afficher ses étapes. En bas, le journal des messages indique « qui → à qui · à quel sujet ». La consigne et le rapport de chaque sous-agent sont enregistrés sous `.cccodroid/agents/` dans le dossier du projet ; appuyez sur « Consigne » ou « Rapport » pour les lire.
- Les chemins dans les réponses s’ouvrent dans la visionneuse ; les liens Web s’ouvrent dans le navigateur intégré.
- Chaque message comporte des boutons d’action. Pour les vôtres : copier, renvoyer, ajouter aux favoris, supprimer. Pour ceux de l’assistant : copier, partager, ajouter aux favoris, supprimer.
- Les tâches en arrière-plan et la liste des tâches s’affichent au-dessus de la zone de saisie. Chaque tâche peut être arrêtée. Lorsque plusieurs tâches tournent en arrière-plan, elles sont regroupées sur une seule ligne ; appuyez dessus pour les afficher.
- Les conversations qui étaient en cours lorsque la passerelle a redémarré ou que le système a arrêté l’application sont marquées « Interrompue » dans la liste. Ouvrez-en une et appuyez sur « Continuer » pour la reprendre. Chaque conversation interrompue a son propre bouton.
- **Titre automatique et changement de nom** : après la première réponse d’une nouvelle conversation, la passerelle choisit un titre en arrière-plan et l’applique quelques secondes plus tard. Vous pouvez configurer ou désactiver cette fonction sous Titre automatique dans Paramètres → Fournisseur et modèle. Pour renommer une conversation, appuyez longuement dessus dans la liste ou choisissez ⋯ → Renommer. Un nom choisi manuellement n’est jamais remplacé.
- **Divers** : dans le menu d’une session, choisissez « Déplacer vers Divers » pour retirer les conversations sans suite du panneau latéral et les ranger dans le dernier groupe de la page Conversations. Celles qui sont épinglées, en cours ou en attente de votre confirmation restent visibles dans le panneau latéral. « Retirer de Divers » permet de remettre une session à sa place.
- La page Conversations permet de rechercher dans le contenu des messages, de filtrer les conversations et d’importer ou d’exporter des archives ZIP. Les conversations supprimées restent dans la corbeille pendant 30 jours.

## Autorisations et sécurité

| Mode | Comportement |
|---|---|
| Me demander (par défaut) | Lit sans demander ; demande votre accord avant de modifier des fichiers, d’exécuter des commandes ou d’accéder à Internet |
| Accepter les modifications | Modifie les fichiers sans demander ; demande toujours votre accord avant d’exécuter des commandes |
| Plan | Se limite à lire et à planifier, puis agit après votre approbation |
| Auto | Le modèle décide quand demander votre accord (expérimental) |
| Refuser sans demander | Toute action nécessitant une approbation est refusée ; prévu pour les exécutions sans surveillance |
| Tout autoriser | Ne demande jamais votre accord ; à réserver aux tâches auxquelles vous faites entièrement confiance |

**Ce que signifie vraiment « Tout autoriser ».** L’assistant cesse de demander votre accord : il peut modifier n’importe quel fichier ou exécuter n’importe quelle commande directement, y compris pour supprimer des éléments, accéder à Internet ou transmettre des données. Le principal risque ne vient pas du modèle lui-même, mais de ce qu’il lit : des pages Web, des fichiers téléchargés, des dépôts tiers ou des tickets peuvent contenir des instructions cachées destinées à l’IA (injection d’invite) qui lui demandent de lire vos clés, de modifier vos réglages ou de transférer un fichier. En mode « Me demander », vous voyez l’étape et pouvez la refuser. En mode « Tout autoriser », ce contrôle disparaît. Par conséquent :

- N’activez ce mode que pour une tâche bien définie, dont vous savez quels fichiers seront touchés, puis revenez au mode précédent.
- Laissez-le désactivé lorsque l’assistant lit des pages Web, des dépôts ou des fichiers dont vous ne connaissez pas la provenance.
- **Confirmer les actions sensibles** (toujours activé, impossible à désactiver) constitue un filet de sécurité. Si l’assistant s’apprête à lire des clés ou des identifiants de connexion (.env, clés SSH, clés API, jeton de la passerelle, etc.), à lire l’écran ou à effectuer des appuis dans d’autres applications, à lire le presse-papiers ou à partager un fichier à l’extérieur de l’application, une carte bordée de rouge vous demande votre accord, même en mode « Tout autoriser ». Si la carte s’affiche sans que vous ayez demandé cette action, refusez-la. La protection ne reconnaît que les formes évidentes et peut être délibérément contournée : ne comptez donc pas sur elle pour rendre le mode « Tout autoriser » sûr.

- Les cartes d’approbation s’affichent sous l’outil concerné et une barre au-dessus de la zone de saisie les garde visibles. Vous pouvez autoriser, toujours autoriser ou refuser, en indiquant éventuellement un motif. Approuver une demande ne rend jamais le mode plus permissif ; pour en changer, utilisez les Paramètres.
- Si l’assistant passe de lui-même en mode Plan alors que « Tout autoriser » est activé, appuyez sur « Approuver, conserver le mode actuel » sur la carte du plan. Le tour reprend dans le mode précédent et le réglage global ne change pas.
- En arrière-plan, vous recevez une notification lorsqu’un tour se termine ou nécessite votre intervention. Depuis une notification, vous pouvez seulement refuser. Pour autoriser, revenez dans l’application et lisez la commande complète.
- Balayer HachiNeo dans les applications récentes ferme l’application. Si rien n’est en cours, la passerelle s’arrête, la notification permanente disparaît et la passerelle ne redémarre pas d’elle-même. Un tour en cours se poursuit et la passerelle s’arrête une fois le tour terminé. Les tâches planifiées sont toujours déclenchées à l’heure prévue par une alarme système.
- Les clés restent dans le dossier privé de l’application. La connexion au compte suit la procédure officielle dans le navigateur ; l’application n’accède jamais à vos identifiants.

## Projets et tâches planifiées

Un **projet** est un dossier de travail qui possède ses propres instructions (CLAUDE.md) et ses réglages par défaut pour le modèle, l’effort de raisonnement et les autorisations. Les conversations lancées dans un projet s’exécutent dans ce dossier et reprennent automatiquement ses instructions.

- Panneau latéral → Projets → Nouveau projet : créez un dossier dans l’espace de travail, utilisez un dossier existant ou clonez un dépôt git. Si vous choisissez un dossier existant, les conversations que vous y avez déjà lancées sont ajoutées automatiquement.
- L’écran d’accueil d’une nouvelle conversation permet de choisir un projet. Une étiquette de projet apparaît alors sous la zone de saisie.
- Appuyez longuement sur une conversation existante ou appuyez sur ⋯, puis choisissez Déplacer vers un projet. L’historique de la conversation est déplacé avec elle.
- La barre de filtres de la page Conversations permet d’afficher un seul projet ou uniquement les conversations créées par des tâches planifiées, reconnaissables à l’icône d’horloge.

Une **tâche planifiée** lance une exécution de l’assistant sur cet appareil à l’heure définie. Personne n’étant là pour donner son accord, toute action qui nécessite votre approbation est refusée. Commencez en lecture seule pendant quelques jours avant d’étendre les autorisations.

- Tous les jours, toutes les semaines, tous les mois, toutes les quelques heures, une seule fois ou selon une expression cron. Le formulaire affiche les deux prochaines heures d’exécution à mesure que vous modifiez les réglages.
- Pour n’être averti que s’il y a quelque chose à signaler, demandez à l’assistant de répondre par une phrase fixe lorsqu’il ne trouve rien (par exemple « Tout est en ordre »), puis réglez les notifications sur Uniquement si un résultat est trouvé.
- Vous pouvez limiter les exécutions aux moments où l’appareil est connecté au Wi-Fi ou en charge, plafonner le coût et la durée de chaque exécution et fixer un plafond journalier. Les points de terminaison Gemini personnalisés ne communiquent généralement pas les coûts ; les plafonds de dépenses ne s’y appliquent donc pas.
- La planification est gérée par la passerelle : les tâches s’exécutent à l’heure prévue lorsque l’application est ouverte ou en arrière-plan. Si le système arrête l’application ou si l’appareil est éteint, l’exécution est manquée. À la prochaine ouverture, le réglage En cas d’exécution manquée de la tâche s’applique ; aucun rattrapage ne se fait en silence.

## Fichiers, terminal et navigateur

- **Fichiers et visionneuse** : modifiez et enregistrez le code directement dans les fichiers. Si un fichier a changé sur le disque, l’application vous demande confirmation avant de l’enregistrer. Les fichiers Markdown, les images, les PDF et le HTML sont prévisualisables directement. Le HTML se recharge lorsqu’il change. Les fichiers UTF-16 et GBK s’ouvrent en lecture seule pour éviter de les corrompre lors de l’enregistrement. Les fichiers Word et Excel s’ouvrent tels quels ; les fichiers PPT et les anciens fichiers .doc nécessitent LibreOffice, installé à la première utilisation.
- **Terminal** : plusieurs onglets et une rangée de touches Esc, Tab, Ctrl et de touches fléchées. Le terminal continue de fonctionner lorsque son panneau est fermé.
- **Navigateur** : saisissez `127.0.0.1:port` pour ouvrir un serveur local. Le bouton ↗ ouvre la page dans le navigateur système ; les pages de connexion s’y ouvrent toujours.

## Grands écrans et écran partagé

La disposition dépend de la largeur de la fenêtre, pas de l’orientation :

- Fenêtre étroite : une colonne ; les fichiers, le terminal et le navigateur occupent tout l’écran.
- Fenêtre large (≥ 840) : conversation et espace de travail à droite ; faites glisser le séparateur ou appuyez deux fois dessus pour rétablir sa position.
- Fenêtre très large (≥ 1000) : le panneau latéral reste ancré à gauche et vous pouvez également faire glisser son bord.

## Points de terminaison Gemini personnalisés

Outre la connexion officielle à Google Antigravity, vous pouvez utiliser une clé API Gemini officielle ou un point de terminaison ou proxy personnalisé compatible avec Gemini :

- **Google AI Studio (clé API Gemini)** : dans Paramètres → Fournisseur et modèle, choisissez « Clé API Gemini (AI Studio) », puis saisissez votre clé API Gemini.
- **Point de terminaison personnalisé compatible avec Gemini** : dans Paramètres → Fournisseur et modèle, choisissez « Point de terminaison personnalisé compatible avec Gemini », puis renseignez l’URL de base, la clé et le nom du modèle par défaut. **Vous pouvez laisser vide l’URL de la liste des modèles** : l’application interroge automatiquement `/v1beta/models` sur le point de terminaison. Si elle y trouve une liste, vous pourrez y sélectionner un modèle. Si le fournisseur ne publie pas de liste, vous pouvez toujours saisir le nom du modèle.

**Exemple de configuration** (ce n’est pas un service réel ; remplacez les valeurs par celles fournies par votre prestataire) :

```text
URL de base : https://proxy.example.com
Modèle par défaut : gemini-3.8-flash
Modèle rapide : gemini-3.8-flash (facultatif)
URL des modèles : https://proxy.example.com/v1beta/models (facultatif)
Modèles supplémentaires (un par ligne) :
gemini-4-neon 1m
gemini-3.8-flash 1m
Fenêtre de contexte : 1m (facultatif ; uniquement si le fournisseur n’indique pas cette valeur)
```

Le choix d’un point de terminaison personnalisé vous appartient ; l’application ne vérifie ni ne recommande ces services. Leur exploitant peut voir votre clé, votre code et vos conversations. N’utilisez donc que des services de confiance et évitez les comptes partagés ou revendus.
- **Fenêtre de contexte** : saisissez la capacité réellement prise en charge par le fournisseur pour ce modèle (`256k`, `1m` ou un nombre entier), ou laissez le champ vide (la mention « capacité inconnue » s’affiche, sans repère de compactage par défaut). Une valeur plus élevée n’augmente pas la capacité du modèle ; elle ne fait que retarder le compactage au-delà du moment où il est nécessaire.
- Le code 401 signifie généralement que la clé appartient à un autre fournisseur ou qu’elle contient des espaces superflus. Le code 429 indique une limite de fréquence ou de quota. Si le texte fonctionne, mais pas les images ou les outils, le modèle lui-même ne les prend probablement pas en charge. Pour isoler le problème, ouvrez une nouvelle conversation et utilisez uniquement du texte.

## Extensions

- **Modules de la boîte à outils** : installez-les ou retirez-les selon vos besoins. Chaque module indique sa fonction, sa taille et ce qui l’utilise. Si vous saisissez une commande manquante dans le terminal, celui-ci vous indique le module qui la fournit.
- **Composants** : les outils volumineux comme Chromium, Blender, Godot, LibreOffice, llama.cpp, les pilotes GPU et les bots QQ (NapCat / SnowLuma natifs) s’installent à la demande. Les signatures sont vérifiées au préalable. Chaque composant fournit une compétence qui indique à l’assistant comment l’utiliser.
- **Invites enregistrées** : créez une invite sous Invites enregistrées, sur la page Extensions. Donnez-lui un nom, par exemple issue, et rédigez le texte à envoyer à l’assistant. Saisissez ensuite `/issue your details` dans la zone de saisie : le texte qui suit le nom remplace `$ARGUMENTS`. Une invite peut s’appliquer à tous les projets ou seulement au projet en cours ; la passerelle la développe automatiquement lors de l’envoi à Antigravity.
- **Plugins, compétences, MCP** : ajoutez-les, modifiez-les et gérez-les sur la page Extensions. Pour modifier directement une entrée MCP, appuyez longuement ou deux fois dessus. Les jetons ne sont jamais réaffichés, seuls leurs noms le sont. Les modifications s’appliquent à partir du prochain message. Plus → Capacités affiche tout ce que l’assistant peut utiliser pendant le tour en cours.
- **pkg** : dans le terminal, `pkg install rust` installe des paquets depuis le dépôt Termux ; `pkg verified` répertorie ceux qui ont été testés sur l’appareil.

## Shizuku et autorisations système

- Paramètres → Appareil et autorisations → Installer et activer. L’activation se fait par débogage sans fil, sans ordinateur, et se rétablit automatiquement après un redémarrage. Si vous avez déjà **Sui** (un module Magisk / KernelSU), il suffit d’autoriser HachiNeo dans Sui ; l’application Shizuku n’est pas nécessaire.
- Une fois le service activé, le terminal et l’assistant peuvent exécuter `priv '<command>'` en tant qu’utilisateur shell. Chaque appel est consigné dans le Journal des commandes privilégiées.
- **Les commandes privilégiées nécessitent votre accord.** Seules les commandes en lecture seule, comme `dumpsys <service>`, `pm list` et `settings get`, sont exécutées immédiatement. Pour toute autre commande, une boîte de dialogue affiche la commande exacte dans HachiNeo et celle-ci n’est exécutée que si vous l’autorisez. Si HachiNeo n’est pas au premier plan ou si une autre commande est déjà en attente, la demande est refusée. Une tâche laissée en arrière-plan s’arrête donc à sa première commande privilégiée. Voici comment assouplir ce contrôle, du réglage le plus restrictif au plus permissif :
  - « Autoriser et ne plus demander pour cette commande pendant 10 minutes » : s’applique uniquement à cette commande exacte.
  - Cochez « Autoriser toutes les commandes privilégiées ultérieures dans cette session » avant de donner votre accord. La session ne demandera plus de confirmation et pourra se poursuivre en arrière-plan. Ce réglage est réinitialisé au redémarrage de l’application et ne s’applique jamais aux tâches planifiées.
  - Paramètres → Appareil et autorisations → « Ne plus confirmer les commandes privilégiées une par une (à vos risques et périls) » : toute commande privilégiée s’exécute directement. L’activation affiche un avertissement : vous assumez la responsabilité des dommages causés par une commande incorrecte, une erreur du modèle ou un script injecté.
  - Quel que soit votre choix, les commandes qui touchent à HachiNeo lui-même ou à Shizuku / Sui sont détectées et soumises à confirmation dans la mesure du possible. Toutes les formes ne peuvent toutefois pas être détectées, par exemple une commande cachée dans un fichier de script.
- **Outils de l’appareil** (désactivés par défaut) : permettent à l’assistant d’envoyer des notifications, d’utiliser le presse-papiers et de partager des fichiers. La lecture de l’écran et les appuis nécessitent le service d’accessibilité, qui peut être activé uniquement pendant l’utilisation.
- **Gestionnaire de mémoire** (désactivé par défaut) : arrête les applications en arrière-plan qui ne figurent pas sur votre liste d’autorisations avant les tâches gourmandes en ressources. Dans le terminal, utilisez `cc-mem run -- <command>`.

## Mises à jour et réparation

- **Mise à jour automatique** (activée par défaut) : Antigravity CLI (agy) télécharge et installe automatiquement ses mises à jour en Wi-Fi. Lorsqu’une nouvelle version de l’application est disponible, sa signature est vérifiée avant que l’installation vous soit proposée. Les mises à jour de la boîte à outils sont téléchargées en Wi-Fi et appliquées à la prochaine ouverture de l’application.
- La boîte à outils peut provenir de GitHub ou d’un fichier local (HachiNeo ne dispose pas de miroir). Si une source se bloque, l’autre prend le relais et reprend le téléchargement. Tout est vérifié à l’aide des empreintes intégrées à l’APK.
- Les mises à jour sont vérifiées à l’aide du manifeste de publication avant tout remplacement. Si une mise à jour est interrompue, elle se termine au prochain lancement ou la version précédente est rétablie.
- Le Journal des réparations, dans Paramètres → Dépannage, consigne chaque installation, vérification et réparation.
- **Deux paquets d’installation** : le paquet habituel `hachineo.apk` cible le SDK 28 et fonctionne sur le plus grand nombre d’appareils. Le paquet `hachineo-36.apk` cible le SDK 36 pour les téléphones plus récents dont le système refuse les applications ciblant un ancien SDK. Les deux offrent les mêmes fonctions et partagent les mêmes données. Vous pouvez passer de l’un à l’autre à tout moment dans Paramètres → Mises à jour → Paquet d’installation. Si le système refuse un jour la version SDK 28, l’application s’en souvient et n’installe plus que des mises à jour pour le SDK 36. Le choix du SDK 28 est alors bloqué. Dans la version SDK 36, les programmes de la boîte à outils sont lancés par le chargeur système. Il peut donc arriver qu’un programme qui recherche ses données relativement à son propre chemin fonctionne mal ; signalez-le si cela se produit.

## Problèmes connus

- Corrigé · Tous les appareils · **La saisie en pinyin n’atteint pas la zone de saisie au premier lancement** : corrigé. Sur les anciennes versions, appuyez en dehors de la zone de saisie, puis de nouveau dedans.
- Contournement · Tous les appareils · **Impossible de faire défiler l’écran** : bug de la WebView du système. L’application le détecte et rétablit le défilement en une seconde environ, tout en restaurant le texte non envoyé. Si cela ne se produit pas, appuyez pendant environ une seconde sur le titre dans la barre supérieure (le nom de la conversation). Le titre s’estompe, le téléphone vibre brièvement et la récupération démarre.
- Contournement · Red Magic / Nubia · **Blocage après environ 90 s en arrière-plan** : dans Infos sur l’application → Utilisation de la batterie, autorisez l’activité en arrière-plan et le démarrage automatique.
- Contournement · Xiaomi / OPPO / vivo / Huawei · **Fermeture agressive des applications en arrière-plan** : réglez l’économie de batterie sur Sans restriction, autorisez le démarrage automatique et verrouillez la carte dans les applications récentes.
- Contournement · ZUI · **« Écran partagé non pris en charge »** : la liste de blocage du mode écran partagé du système n’est plus à jour. Réinstallez l’application par-dessus la version existante ou redémarrez l’appareil.
- En cours d’analyse · Tous les appareils · **La barre supérieure affiche « UI script error: Script error. »** : lorsque le code exécuté dans la page par le shell Android échoue, WebView ne renvoie que cette ligne, sans indiquer d’où vient l’erreur. Le message indique désormais « <entry point>: <reason> », de sorte qu’une capture d’écran suffit pour retrouver l’origine du problème. L’application continue généralement de fonctionner.
- En cours d’analyse · Samsung · **Blocage sur « En attente de la passerelle… » après le lancement** : signalé une fois. La passerelle fonctionnait en réalité et l’application s’est ouverte après deux à trois minutes. La cause est toujours à l’étude. Attendez un peu plus longtemps plutôt que de fermer l’application d’un balayage et de la rouvrir. Une fois l’application ouverte, envoyez un dossier de diagnostic depuis Paramètres → Dépannage.
- En cours d’analyse · Red Magic · **Les nouvelles conversations échouent avec « Failed to fetch » après la réouverture de l’application** : la connexion à la passerelle est perdue et revient après le redémarrage du téléphone. Le problème est toujours à l’étude. S’il se produit, envoyez un dossier de diagnostic depuis Paramètres → Dépannage.
- En cours d’analyse · Appareils sans Snapdragon · **Composants GPU indisponibles** : la plupart nécessitent Snapdragon. Les GPU Mali, notamment sur les puces MediaTek, peuvent utiliser gpu-driver-mali. Exynos et Kirin ne sont pas encore pris en charge.

## Dépannage

Commencez par Paramètres → Dépannage → Historique des vérifications, puis consultez le Journal des réparations. Si cela ne suffit pas, envoyez un Dossier de diagnostic à la personne qui vous aide ou utilisez Signaler sur GitHub : les informations sur l’appareil et le système ainsi que les résultats de l’autotest sont renseignés automatiquement, sans inclure vos clés ni vos messages.

Pour renforcer temporairement les autorisations ou diagnostiquer un problème lié aux commandes personnalisées ou aux outils de l’appareil, activez le **Mode sécurisé** sous Paramètres → Comportement d’Antigravity. Les autorisations reviennent au mode Par défaut (demander), et les outils intégrés de l’appareil ainsi que le développement des commandes personnalisées sont suspendus jusqu’à la désactivation du mode, sans modification des fichiers locaux.
