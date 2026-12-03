# Distributed Video Processing Platform

**Structure du projet — version 1.1**  
Référence : [PROJECT_SPECIFICATION.md](PROJECT_SPECIFICATION.md)

## 1. Objectif

Organiser le dépôt GitHub et les dépendances pour développer trois applications Java indépendantes et une interface React, sans microservices ni Spring Boot. Les modules internes du Main Server restent dans une même application et partagent une instance de `DB`.

## 2. Organisation du dépôt

```text
video-processing-platform/
├── pom.xml
├── README.md
├── .gitignore
├── docs/
│   ├── PROJECT_SPECIFICATION.md
│   ├── PROJECT_STRUCTURE.md
│   ├── main-server/
│   │   ├── MAIN_SERVER.md
│   │   ├── DB_MODULE.md
│   │   ├── HTTP_MODULE.md
│   │   ├── VIDEO_PROCESSING_MODULE.md
│   │   └── STORAGE_ACCESS_MODULE.md
│   ├── video-worker/VIDEO_WORKER.md
│   ├── storage-server/STORAGE_SERVER.md
│   ├── web-client/WEB_CLIENT.md
│   ├── communication/
│   │   ├── REST_API.md
│   │   ├── JMS_CONTRACT.md
│   │   └── GRPC_CONTRACTS.md
│   └── DEPLOYMENT.md
├── shared-contracts/
│   ├── pom.xml
│   └── src/main/
│       ├── java/
│       └── proto/
│           ├── storage.proto
│           └── job_control.proto
├── main-server/
│   ├── pom.xml
│   └── src/main/
│       ├── java/
│       └── resources/
├── video-worker/
│   ├── pom.xml
│   └── src/main/
│       ├── java/
│       └── resources/
├── storage-server/
│   ├── pom.xml
│   └── src/main/
│       ├── java/
│       └── resources/
└── web-client/
    ├── package.json
    ├── package-lock.json
    ├── vite.config.js
    ├── index.html
    ├── public/
    └── src/
```

Cette arborescence représente la cible du dépôt, et non des fichiers déjà implémentés. Les tests Java suivent la convention `src/test/java`. Les documents non encore rédigés seront ajoutés progressivement.

## 3. Organisation Maven

Le `pom.xml` racine utilise le packaging `pom` et agrège quatre modules :

| Module Maven | Packaging | Rôle |
|---|---|---|
| `shared-contracts` | JAR | Contrats Protobuf générés et messages JMS communs |
| `main-server` | JAR exécutable | Serveur HTTP, orchestration et données métier |
| `video-worker` | JAR exécutable | Consommation JMS et traitement vidéo |
| `storage-server` | JAR exécutable | Service gRPC de stockage |

Décision : Java 21, `groupId` = `com.videoplatform`, version initiale `0.1.0-SNAPSHOT`. Le POM parent centralise les versions des dépendances et des plugins. Chaque application produit un JAR autonome avec ses dépendances ; aucun couplage direct entre les trois applications Java.

`shared-contracts` ne contient ni logique métier, ni persistance, ni accès réseau propre. La génération des classes Protobuf et des stubs gRPC a lieu lors de la compilation Maven ; ne pas modifier les fichiers générés.

### Dépendances principales

| Dépendance / outil | Utilisateurs |
|---|---|
| gRPC Java, Protobuf | `shared-contracts` et les trois applications |
| Transport gRPC (Netty shaded) | Les trois applications |
| Jakarta Messaging, client Artemis Jakarta | Main Server, Video Worker |
| Jackson Databind | Main Server, Video Worker |
| `jdk.httpserver` (API du JDK) | Main Server |
| JUnit Jupiter | Tests Java |
| FFmpeg et FFprobe (exécutables externes) | Video Worker |
| React, React DOM, Vite | Web Client uniquement |

Le broker ActiveMQ Artemis est un composant d’infrastructure exécuté séparément, pas un module Maven. Le frontend utilise npm, pas Maven. Les versions validées sont fixées ci-dessous ; conserver leur cohérence entre modules.

## 4. Packages et responsabilités

Préfixe commun : `com.videoplatform`. Les noms ci-dessous définissent des frontières de responsabilité ; les classes détaillées seront précisées dans les documents correspondants.

| Application | Package (après le préfixe) | Responsabilité |
|---|---|---|
| Contrats | `contracts.jms` | DTO de messages de jobs et types communs |
| Contrats | `contracts.grpc.storage` | Messages et stubs générés du stockage |
| Contrats | `contracts.grpc.jobcontrol` | Messages et stubs générés du suivi des jobs |
| Main Server | `mainserver` | Point d’entrée `MainServer`, assemblage et arrêt |
| Main Server | `mainserver.config` | Configuration |
| Main Server | `mainserver.http` | HTTP, routing et fichiers statiques |
| Main Server | `mainserver.http.controller` | Contrôleurs REST |
| Main Server | `mainserver.http.auth` | Authentification et contrôle des sessions |
| Main Server | `mainserver.db` | `DB`, accès synchronisé et persistance JSON |
| Main Server | `mainserver.db.model` | `User`, `Session`, `Video`, `Job` et états |
| Main Server | `mainserver.processing` | `JobManager`, règles métier et finalisation |
| Main Server | `mainserver.processing.jms` | Publication des jobs |
| Main Server | `mainserver.processing.grpc` | Service gRPC de suivi |
| Main Server | `mainserver.storage` | Client gRPC du stockage et streaming |
| Video Worker | `worker` | Point d’entrée `VideoWorker` et cycle de vie |
| Video Worker | `worker.config` | Configuration |
| Video Worker | `worker.jms` | Consommation et confirmation des messages |
| Video Worker | `worker.processing` | Exécution des jobs, FFmpeg et FFprobe |
| Video Worker | `worker.grpc` | Clients du stockage et du suivi |
| Storage Server | `storage` | Point d’entrée `StorageServer` |
| Storage Server | `storage.config` | Configuration |
| Storage Server | `storage.grpc` | Implémentation du service gRPC |
| Storage Server | `storage.files` | Gestion des chemins, fichiers et flux |

### Règles de dépendance

- Chaque application Java dépend de `shared-contracts`, jamais des autres applications Java.
- Les contrôleurs HTTP utilisent les modules métier, DB et stockage ; ils ne manipulent pas directement les fichiers JSON ni JMS.
- Le module de traitement utilise DB, le producteur JMS et le client de stockage si nécessaire. Le service gRPC de suivi délègue au gestionnaire des jobs.
- Les workers et le Storage Server ne lisent jamais les données JSON du Main Server.
- Les DTO réseau et les modèles métier sont séparés. Ne partager que les types nécessaires aux contrats de communication.

## 5. Web Client

```text
web-client/src/
├── main.jsx
├── App.jsx
├── api/
├── components/
├── pages/
├── hooks/
└── styles/
```

SPA React en JavaScript. `api/` centralise les appels `fetch()` ; `pages/` contient les vues de connexion, profil et vidéos ; `hooks/` peut contenir le suivi périodique des traitements. Éviter les bibliothèques de gestion d’état complexes en V1.

En développement, Vite relaie les requêtes `/api/` vers le Main Server (port 8080). En production, le Main Server sert le build `web-client/dist/` et l’API sur la même origine. Le dossier du build est configurable ; aucun serveur Node.js n’est requis en production.

## 6. Configuration et données d’exécution

Chaque application possède une configuration par défaut dans `src/main/resources/application.properties`. Les valeurs de déploiement (adresses, ports, chemins et secrets) sont surchargeables via un fichier externe ou des variables d’environnement. Les ports et noms validés figurent ci-dessous ; `DEPLOYMENT.md` précisera les commandes et la configuration complète.

| Composant | Données et paramètres |
|---|---|
| Main Server | `data/` : sessions, utilisateurs, vidéos et jobs JSON ; dossier frontend ; adresse du broker et du stockage ; limite d’upload de 2 Gio |
| Video Worker | `temp/` : répertoire par job ; identifiant du worker ; adresses du broker, du Main Server et du stockage ; chemins FFmpeg/FFprobe ; 4 threads d’encodage par défaut |
| Storage Server | `storage/` : sous-dossier par vidéo ; fichiers originaux et résultats ; taille des chunks gRPC (64 Kio par défaut) |
| Artemis | Configuration du broker, queue persistante et données du broker |

Ces chemins sont propres à chaque instance et ne dépendent pas d’un chemin absolu codé en dur. Les données métier, vidéos, fichiers temporaires, secrets, `target/`, `node_modules/` et `dist/` sont exclus de Git. Un jeu de données de démonstration sans secrets réels peut être versionné séparément et servir à initialiser les données locales.

## 7. Compilation et exécution

Depuis la racine du dépôt, une fois les POM implémentés :

```bash
mvn clean verify
```

Compilation du frontend :

```bash
cd web-client
npm ci
npm run build
```

Ordre de lancement proposé : broker Artemis, Storage Server, Main Server, puis un ou plusieurs Video Workers. Le navigateur accède au Main Server. Les commandes exactes de lancement seront documentées dans `DEPLOYMENT.md`.

Le scaling des workers consiste à lancer le même artefact avec un identifiant et un dossier temporaire distincts ; aucune recompilation ni nouvelle queue n’est nécessaire. Le clustering du Main Server est hors périmètre V1.

## 8. Conventions et critères de validation

Documentation en français ; code, commentaires, noms de packages, classes, méthodes, champs et contrats en anglais. Préférer une organisation simple, sans couches ou abstractions inutiles.

La structure est validée lorsque Maven compile les modules, les contrats générés sont accessibles aux applications, les trois applications sont lançables indépendamment, le frontend est compilable séparément et le Main Server peut servir son build. Les tests fonctionnels et les détails des contrats seront définis dans les documents suivants.

## 9. Versions et dépendances validées

| Outil / dépendance | Version |
|---|---|
| OpenJDK | 21 LTS |
| Maven | 3.9.11 |
| `jakarta.jms:jakarta.jms-api` | 3.1.0 |
| `org.apache.artemis:artemis-jakarta-client` et broker Artemis | 2.53.0 |
| `io.grpc:grpc-bom`, `grpc-netty-shaded`, `grpc-protobuf`, `grpc-stub`, `protoc-gen-grpc-java` | 1.85.0 |
| `com.google.protobuf:protobuf-java`, `protoc` | 3.25.9 |
| `com.fasterxml.jackson.core:jackson-databind` | 2.21.3 |
| `com.fasterxml.jackson.datatype:jackson-datatype-jsr310` | 2.21.3 |
| `javax.annotation:javax.annotation-api` | 1.3.2 |
| `org.junit.jupiter:junit-jupiter` | 5.13.4 |
| Node.js | 22.22.0 |
| `react`, `react-dom` | 19.2.8 |
| `vite` | 7.3.8 |
| `@vitejs/plugin-react` | 5.1.4 |
| FFmpeg et FFprobe | 8.1.3 |

| Plugin Maven | Version |
|---|---|
| `maven-compiler-plugin` | 3.14.1 |
| `maven-surefire-plugin` | 3.5.4 |
| `maven-shade-plugin` | 3.6.1 |
| `protobuf-maven-plugin` | 0.6.1 |
| `os-maven-plugin` | 1.7.1 |

Centraliser les versions dans le POM parent (`dependencyManagement`, BOM et `pluginManagement`), configurer la compilation avec `release=21`, aligner les versions de génération et d’exécution Protobuf. Utiliser Shade pour les JAR autonomes en préservant les descripteurs de services nécessaires. Verrouiller le frontend via `package-lock.json`. Les versions sont les cibles approuvées ; aucun build conjoint ni test de résolution complet n’a encore été effectué. Vérifier la résolution, les dépendances transitives et les alertes de sécurité lors du premier build.

Références de vérification partielle : [Artemis](https://artemis.apache.org/components/artemis/documentation/latest/using-jms.html), [gRPC Java](https://github.com/grpc/grpc-java), [Jackson](https://central.sonatype.com/artifact/com.fasterxml.jackson.core/jackson-databind/2.21.3), [React](https://react.dev/versions), [FFmpeg](https://ffmpeg.org/releases/), [Node.js](https://nodejs.org/en/blog/release/v22.22.0).

## 10. Configuration réseau et contrats

| Composant | Port / destination par défaut |
|---|---|
| Main Server HTTP | 8080 |
| Main Server gRPC Job Control | 50051 |
| Storage Server gRPC | 50052 |
| Artemis Core/TCP | 61616 |
| Console Artemis | 8161 |
| Vite dev | 5173 |
| Worker | Connexions sortantes uniquement |

Les interfaces d’écoute sont distinctes des adresses de destination, configurables par application. Utiliser `localhost` pour les connexions locales et les IP/DNS appropriés en déploiement distribué. Ne pas exposer les services internes sans nécessité.

Contrats approuvés : REST sous `/api/` sans version, endpoint unique `/api/get-video-asset`, JMS `video.jobs` (ANYCAST), gRPC `StorageService` et `JobControlService`. Le détail des routes et des paramètres validés figure dans `PROJECT_SPECIFICATION.md`. Les fichiers `REST_API.md`, `JMS_CONTRACT.md` et `GRPC_CONTRACTS.md` seront rédigés après validation des derniers détails de l’étape 4.2.

**Statut :** structure, versions cibles, ports et principes de communication validés ; implémentation et tests à réaliser.

