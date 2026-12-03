# Deployment — Spécification de lancement et validation

Version 1.0 · Distributed Video Processing Platform · V1

Références : [projet](PROJECT_SPECIFICATION.md), [structure et versions](PROJECT_STRUCTURE.md), [contrat REST](communication/REST_API.md), [JMS](communication/JMS_CONTRACT.md), [gRPC](communication/GRPC_CONTRACTS.md), [Main Server](main-server/MAIN_SERVER.md), [Worker](video-worker/VIDEO_WORKER.md), [Storage Server](storage-server/STORAGE_SERVER.md).

## 1. Périmètre et prérequis

Déploiement initial sur une machine de développement, puis démonstration sur plusieurs machines du LAN si souhaité. Une instance Main Server, une instance Storage Server, un broker persistant, un ou plusieurs Video Workers. Aucun cluster Main Server, aucune orchestration Docker/Kubernetes obligatoire, aucun serveur Node.js en production. Les commandes suivantes définissent la procédure cible après implémentation des POM et applications ; elles n'ont pas encore été exécutées sur ce projet.

Versions approuvées : Java 21 LTS, Maven 3.9.11, Artemis 2.53.0, Node.js 22.22.0, FFmpeg/FFprobe 8.1.3. Versions des dépendances et plugins : PROJECT_STRUCTURE.md est la référence, sans changement. Les versions exactes sont des cibles approuvées, à vérifier dans les dépôts lors du premier build ; ne pas supposer leur résolution ni leur compatibilité testées. Si une version est introuvable ou incompatible, consigner la correction et aligner le POM parent, le lockfile ou les binaires concernés avant de poursuivre.

FFmpeg doit être disponible sur chaque machine worker avec libx264, AAC et libmp3lame. Prévoir espace disque suffisant : originaux et plusieurs résultats (2 Gio max par fichier), espace temporaire stockage pour chaque transfert, plus original et résultat locaux par worker (~4 Gio au maximum de taille, avec marge). La RAM ne doit pas être proportionnelle à la taille des vidéos ; les codecs peuvent cependant utiliser de la mémoire de travail importante. Ajuster le nombre de workers aux ressources CPU/disque/réseau.

Vérification des prérequis :

```bash
java -version
mvn -version
node --version
npm --version
ffmpeg -version
ffprobe -version
ffmpeg -encoders
```

## 2. Build du projet

Depuis la racine du dépôt :

```bash
mvn clean verify
cd web-client
npm ci
npm run build
cd ..
```

Lors de la première création du frontend, générer et versionner `package-lock.json` avant d'utiliser `npm ci` sur les autres machines. Les POM enfants héritent du parent, compilent en Java 21 et produisent un JAR autonome par application avec Main-Class et descripteurs de services gRPC préservés. Nom des JAR cible : `<artifactId>-0.1.0-SNAPSHOT.jar` (configurer Shade pour remplacer l'artefact principal). Le module `shared-contracts` génère les stubs, n'est pas lancé comme application. Compiler les deux `.proto` tels que définis dans GRPC_CONTRACTS.md avant les applications.

## 3. Configuration commune

Chaque application charge `application.properties` embarqué, puis le fichier externe `--config <path>`, puis les variables d'environnement explicitement mappées. Convention proposée : nom de variable = propriété en majuscules, points remplacés par `_`, camelCase conservé sans séparateur additionnel (`storage.maxFileSizeBytes` → `STORAGE_MAXFILESIZEBYTES`). Implémenter le mapping de façon uniforme ; ne pas inventer plusieurs alias. Toutes les adresses sont configurables, distinguer les interfaces d'écoute des destinations. Les chemins relatifs sont résolus par rapport au répertoire courant du processus ; lancer depuis la racine ou fournir des chemins absolus. Exemple de fichiers `config/*.properties` non secrets ; secrets réels non versionnés.

| Service | Port | Client / accès |
|---|---:|---|
| Main Server HTTP | 8080 | Navigateur / Vite dev |
| Job Control gRPC | 50051 | Workers |
| Storage gRPC | 50052 | Main Server, workers |
| Artemis Core/TCP | 61616 | Main Server, workers |
| Console Artemis | 8161 | Administration uniquement |
| Vite dev | 5173 | Navigateur (développement) |
| Worker | — | Connexions sortantes |

### Main Server (`config/main-server.properties`)

```properties
http.host=127.0.0.1
http.port=8080
http.threadPoolSize=16
http.requestQueueSize=32
http.maxConcurrentTransfers=8
http.maxJsonBodyBytes=65536
http.frontendDirectory=./web-client/dist
http.apiOnly=false
http.allowedOrigins=http://localhost:8080,http://localhost:5173
http.sessionDurationHours=24
job.control.bindHost=127.0.0.1
job.control.port=50051
job.control.threadPoolSize=8
job.leaseSeconds=30
job.recoveryIntervalSeconds=5
storage.host=localhost
storage.port=50052
storage.maxFileSizeBytes=2147483648
storage.chunkSizeBytes=65536
upload.maxFileSizeBytes=2147483648
jms.broker.url=tcp://localhost:61616
jms.queue.name=video.jobs
jms.dlq.name=video.jobs.dlq
jms.redeliveryDelayMillis=5000
jms.maxDeliveryAttempts=3
data.directory=./data
data.saveIntervalSeconds=5
security.passwordIterations=600000
grpc.maxInboundMessageSize=1048576
grpc.unaryTimeoutSeconds=5
grpc.transferTimeoutSeconds=1800
shutdown.graceSeconds=30
```

### Storage Server (`config/storage-server.properties`)

```properties
storage.bindHost=127.0.0.1
storage.port=50052
storage.directory=./storage
storage.maxFileSizeBytes=2147483648
storage.chunkSizeBytes=65536
storage.threadPoolSize=8
storage.maxConcurrentTransfers=8
grpc.maxInboundMessageSize=1048576
shutdown.graceSeconds=30
```

`storage.bindHost` complète les paramètres du document Storage Server pour le déploiement réseau. Une seule instance par dossier ; fichiers partiels dans `storage/.tmp/`, sur le même système de fichiers que les destinations. Utiliser un répertoire non accessible directement par HTTP.

### Video Worker (`config/worker-01.properties`)

```properties
worker.id=worker-01
worker.tempDirectory=./temp/worker-01
worker.progressIntervalMillis=1000
worker.processTimeoutSeconds=3600
worker.busyWaitSeconds=35
worker.maxOutputSizeBytes=2147483648
ffmpeg.executable=ffmpeg
ffprobe.executable=ffprobe
ffmpeg.threads=4
jms.broker.url=tcp://localhost:61616
jms.queue.name=video.jobs
jms.consumerWindowSize=0
job.control.host=localhost
job.control.port=50051
storage.host=localhost
storage.port=50052
storage.chunkSizeBytes=65536
grpc.maxInboundMessageSize=1048576
grpc.unaryTimeoutSeconds=5
grpc.transferTimeoutSeconds=1800
shutdown.graceSeconds=30
```

Un job actif par worker. `worker.id` est un préfixe opérationnel ; générer un UUID d'instance pour l'identité envoyée à StartJob, y compris après redémarrage. Adapter le dossier temporaire pour une deuxième instance.

## 4. Broker Artemis

Installer la distribution cible approuvée (voir versions) et créer une instance locale. Exemple de commandes Linux depuis un shell, adapter chemins et `.cmd` sur Windows. Les commandes interactives doivent utiliser des identifiants propres à la démo ; ne pas les publier dans Git ni les réutiliser ailleurs.

```bash
/path/to/artemis/bin/artemis create ./runtime/artemis
```

Configurer l'instance avec les sections `addresses` et `address-settings` de JMS_CONTRACT.md. Les deux queues durables ANYCAST sont `video.jobs` (métier) et `video.jobs.dlq` (technique). Activer persistance, 5 s de redelivery et 3 livraisons maximum pour video.jobs. La DLQ est surveillée par le Main Server ; elle ne doit pas perdre ses messages sur rollback. Ajouter une règle spécifique pour `video.jobs.dlq` avec délai de 5 s et `max-delivery-attempts=-1`, sans réacheminement circulaire ni expiration automatique ; vérifier le comportement avec la version Artemis installée. Ne pas configurer auto-delete sur ces queues. Autoriser producteur/consommateur sur les seules queues nécessaires et interdire l'accès anonyme. Limiter la console 8161 à l'administration locale. En développement distribué, limiter l'accepteur 61616 aux machines autorisées.

Démarrer le broker :

```bash
./runtime/artemis/bin/artemis run
```

Main Server et workers reçoivent leurs identifiants broker via les variables `JMS_USERNAME` et `JMS_PASSWORD` (mapping `jms.username`, `jms.password`). Configurer les permissions nécessaires. Ne pas stocker de mots de passe réels dans les exemples ou dans les arguments CLI visibles.

## 5. Données et utilisateurs de démonstration

Le Main Server initialise au premier démarrage `data/sessions.json`, `data/users.json`, `data/videos.json`, `data/jobs.json`. Sessions, vidéos et jobs commencent vides. Proposer un mécanisme de bootstrap uniquement si le jeu de données n'existe pas : lire deux paires d'identifiants de démonstration depuis configuration externe/variables `DEMO_USER1_USERNAME`, `DEMO_USER1_PASSWORD`, `DEMO_USER2_USERNAME`, `DEMO_USER2_PASSWORD`; noms d'affichage et ID fixes (1 et 2), hacher avant d'écrire `users.json` avec PasswordHasher. En cas de paramètres manquants, arrêter le premier démarrage avec une indication non sensible. Ne jamais réinitialiser des utilisateurs existants ou écrire leurs mots de passe en clair. Fournir les deux comptes au binôme par un canal approprié. En V1, inscription hors périmètre.

Exclure de Git : `data/`, `storage/`, `temp/`, `runtime/`, configurations locales avec secrets, logs, `target/`, `node_modules/`, `dist/`. Versionner le README, documents, exemples non secrets, POM et package-lock. Sauvegarder les données et le stockage avant une opération de maintenance ; ne pas effacer la queue persistante pour résoudre un simple échec de worker.

## 6. Ordre de lancement local

Dans des terminaux distincts, depuis la racine du dépôt (après build et démarrage Artemis) :

```bash
java -jar storage-server/target/storage-server-0.1.0-SNAPSHOT.jar --config config/storage-server.properties
```

```bash
java -jar main-server/target/main-server-0.1.0-SNAPSHOT.jar --config config/main-server.properties
```

```bash
java -jar video-worker/target/video-worker-0.1.0-SNAPSHOT.jar --config config/worker-01.properties
```

Ouvrir `http://localhost:8080`. En développement frontend, mettre `http.apiOnly=true` si aucun build disponible, puis `cd web-client && npm run dev` et ouvrir `http://localhost:5173`. Utiliser localhost de façon cohérente pour les cookies et Origin. Vite proxy `/api/` vers 8080.

Pour le scaling, créer `config/worker-02.properties` à partir du premier (préfixe et dossier temporaire différents), puis lancer le même JAR avec ce fichier. Les instances peuvent être sur des machines distinctes. Ne pas créer une autre queue ou dupliquer le Main Server. Les ressources CPU doivent permettre 4 threads d'encodage par job ; réduire la configuration si nécessaire.

## 7. Déploiement sur plusieurs machines

Exemple logique : Main Server sur machine A, Storage Server sur B, Artemis sur A ou C, workers sur A/D/E. Les clients web utilisent l'adresse HTTP de A. Les workers configurent `job.control.host` vers A, `storage.host` vers B et `jms.broker.url` vers le broker. Main Server utilise B et le broker. Configurer `job.control.bindHost`, `storage.bindHost` et l'accepteur Artemis sur une interface LAN autorisée. Configurer `http.host` et `http.allowedOrigins` avec l'origine exacte utilisée par le navigateur. Un worker n'ouvre aucun port entrant.

V1 : HTTP/gRPC internes sans TLS seulement pour un réseau de démonstration de confiance. Utiliser pare-feu, ports internes non accessibles depuis Internet, comptes de démo sans données personnelles réelles. Ne pas exposer FFmpeg à des fichiers non fiables sur une machine sensible. Sécurité de production, TLS, authentification gRPC, sauvegarde automatique, stockage répliqué et cluster Main Server restent hors périmètre.

## 8. Arrêt, maintenance et reprise

Arrêter les workers en premier pour permettre commit/rollback ; ensuite Main Server (arrêt des requêtes et sauvegarde DB), Storage Server, puis broker. Attendre les délais de grâce et vérifier les journaux. En cas de crash, ne pas nettoyer manuellement les files JMS ; redémarrer selon l'ordre normal. Main Server réconcilie les fichiers JSON et les jobs non publiés ; Artemis redistribue les messages non confirmés ; DLQ traitée automatiquement. Storage Server nettoie ses `.part` au démarrage. Les workspaces de workers arrêtés peuvent être nettoyés après vérification.

Limite connue : le Storage Server ne porte pas attemptId ; un résultat orphelin ambigu n'est pas réutilisé automatiquement. Suivre la procédure de maintenance du VIDEO_PROCESSING_MODULE.md : suspendre les soumissions/republications, arrêter les workers concernés, attendre fin des transferts, vérifier état métier et supprimer uniquement l'asset non référencé via DeleteFile avant retry. Ne jamais supprimer un asset COMPLETED ni supposer qu'un fichier présent est le bon résultat. Les uploads originaux sans référence métier après crash sont également à diagnostiquer avant suppression. Pas de garantie de récupération automatique si les données persistantes Artemis sont détruites.

## 9. Plan de validation de bout en bout

| Test | Résultat attendu |
|---|---|
| Build Maven/npm et proto | Modules compilés, JAR exécutables, SPA buildée |
| Login, profil, logout | Session persistée et invalidée, hash jamais renvoyé |
| Deux utilisateurs | Aucun accès aux vidéos de l'autre |
| Upload MP4/MOV | Original stocké à distance, analyse et miniature terminées |
| Upload > 1 Mio et proche de 2 Gio | Streaming, mémoire bornée, contenu intact (hash) |
| Resize 320x240 + extraction | Fichiers MP4/H.264 exact et MP3, progression indépendante |
| Fermeture/reconnexion web | Jobs continuent, états retrouvés |
| Deux workers | Deux jobs distincts simultanés, une queue |
| Arrêt brutal d'un worker | Redelivery, rejet callbacks périmés ; état final cohérent ou FAILED |
| Trois livraisons échouées | DLQ traitée automatiquement |
| Broker indisponible lors d'une soumission | 503 possible ; intention durable reprise sans nouveau jobId |
| Stockage interrompu | Fichier partiel non visible, ressources libérées |
| Main Server interrompu entre sauvegardes | Réconciliation des jobs/états, pas de succès inventé |
| Résultat orphelin | Aucun téléchargement sans état COMPLETED ; procédure de maintenance |
| Redémarrage normal | Données et résultats conservés |

Démo vidéo 2–3 minutes : présenter composants et technologies, login/upload, lancer deux traitements, fermer et rouvrir l'interface, montrer progression/résultat, télécharger, illustrer deux workers si possible. README : prérequis, configuration, commandes, limitations, participation GitHub du binôme. Les tests ci-dessus sont des critères à exécuter, pas des résultats obtenus.
