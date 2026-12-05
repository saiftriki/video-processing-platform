# Distributed Video Processing Platform

Mini-projet universitaire DAR : une application web répartie pour envoyer des vidéos, lancer des traitements et télécharger les résultats. Les traitements continuent lorsque le navigateur est fermé.

---

## Fonctionnalités

- Connexion avec un compte de démonstration et modification du profil.
- Upload de vidéos MP4 ou MOV jusqu’à 2 Gio, affichage des métadonnées et d’une miniature.
- Redimensionnement en plusieurs versions et extraction audio en MP3.
- Suivi de la progression et téléchargement de l’original et des résultats disponibles.
- Accès limité aux vidéos de chaque utilisateur.

## Technologies et architecture

| Composant | Technologie et rôle |
| --- | --- |
| Web Client | React, React Router, Vite et CSS ; interface web |
| Main Server | Java 21, HTTP REST, Jackson et fichiers JSON ; authentification et orchestration |
| Broker | ActiveMQ Artemis et JMS ; distribution persistante des jobs |
| Video Workers | Java, FFmpeg et FFprobe ; analyse et traitement des vidéos |
| Storage Server | Java et gRPC ; stockage et transfert des fichiers en streaming |
| Contrats | Protocol Buffers et gRPC pour le stockage et le suivi des jobs |

Le Main Server est le seul propriétaire des données métier. Chaque worker traite un job à la fois ; plusieurs workers peuvent consommer la même file. Les fichiers vidéo sont transférés par streaming entre les services.

```text
Navigateur <-- REST --> Main Server -- JMS --> Artemis --> Video Workers
                            |                               |
                            +------ gRPC ------> Storage Server
                            <-- gRPC : suivi des jobs ------+
```

---

## Démarrage local

### Prérequis

Sous Linux, installer Java 21, Maven 3.9, Node.js 22, npm, FFmpeg et FFprobe. Une instance ActiveMQ Artemis 2.53.0 doit être configurée dans `runtime/artemis`, avec authentification et les files `video.jobs` et `video.jobs.dlq`. Les versions de référence et la configuration du broker sont détaillées dans [DEPLOYMENT.md](docs/DEPLOYMENT.md).

Sous Windows, une distribution Linux avec [WSL 2](https://learn.microsoft.com/fr-fr/windows/wsl/install) peut servir d’environnement de lancement : installer ces outils et configurer Artemis dans la distribution, puis exécuter les commandes depuis son terminal. Cette possibilité n’a pas encore été testée sur ce projet.

### Compilation

Depuis la racine du projet :

```bash
mvn clean verify
cd web-client
npm ci
npm run build
cd ..
```

Le Main Server sert ensuite le client compilé depuis `web-client/dist/`.

### Lancement et arrêt

```bash
bash dev/services.sh all
```

Le script demande les identifiants Artemis et, lors de l’initialisation des données, ceux de deux comptes de démonstration. Ouvrir [http://localhost:8080](http://localhost:8080) et utiliser un compte de l’application. Les journaux se trouvent dans `runtime/services/`.

Pour démarrer deux workers, puis arrêter les services lancés par le script :

```bash
bash dev/services.sh all --workers 2
bash dev/services.sh stop
```

Pour le lancement séparé des services, le développement avec Vite et le dépannage, consulter le [guide de développement](dev/README.md).

## Essayer l’application

1. Se connecter, choisir une vidéo MP4 ou MOV et lancer son upload.
2. Attendre l’analyse, puis demander un redimensionnement ou une extraction audio. Les dimensions doivent être positives, paires et strictement inférieures aux dimensions originales correspondantes.
3. Fermer puis rouvrir l’onglet : les traitements continuent côté serveur. Télécharger les résultats lorsqu’ils sont prêts.
4. Se connecter avec le second compte pour vérifier l’isolation des vidéos.

## Tests

Les tests Java sont exécutés avec la compilation complète :

```bash
mvn clean verify
```

Le build du client se vérifie avec `npm ci` puis `npm run build` dans `web-client/`. Le [plan de validation](docs/DEPLOYMENT.md#9-plan-de-validation-de-bout-en-bout) décrit également les scénarios de bout en bout.

## Structure du projet

```text
├── main-server/       Serveur HTTP, données métier et orchestration
├── storage-server/    Stockage et transferts gRPC
├── video-worker/      Consommation des jobs et traitements FFmpeg
├── shared-contracts/  Contrats JMS et Protobuf partagés
├── web-client/        Interface React et configuration Vite
├── config/            Configuration des services
├── dev/               Scripts et guide de développement local
├── docs/              Spécifications et contrats de communication
└── pom.xml            Projet Maven multi-module
```

## Configuration et données

Les fichiers de `config/` configurent les services. Les données métier locales sont enregistrées dans `data/`, les médias dans `storage/` et les données du broker dans `runtime/artemis/`. Les identifiants sont demandés au lancement ; ne pas les ajouter aux fichiers versionnés.

| Service | Port par défaut |
| --- | ---: |
| HTTP Main Server | 8080 |
| gRPC Job Control | 50051 |
| gRPC Storage Server | 50052 |
| Artemis | 61616 |
| Console Artemis | 8161 |
| Vite en développement | 5173 |

Pour réinitialiser les données locales, arrêter tous les services puis suivre les instructions et les précautions du [guide de développement](dev/README.md#réinitialisation-locale).

## API REST

Les routes utilisent le préfixe `/api/` ; les routes autres que la connexion nécessitent une session valide.

| Méthode | Route | Utilisation |
| --- | --- | --- |
| POST | `/api/login` | Connexion |
| DELETE | `/api/logout` | Déconnexion |
| GET, PUT | `/api/user` | Consulter ou modifier le profil |
| GET | `/api/videos` | Lister les vidéos et leurs traitements |
| POST | `/api/upload-video` | Envoyer une vidéo |
| PUT | `/api/video/resize` | Demander un redimensionnement |
| PATCH | `/api/video/extract-audio` | Demander une extraction audio |
| GET | `/api/get-video-asset` | Récupérer un fichier vidéo, audio ou une miniature |

Les paramètres et réponses sont décrits dans le [contrat REST](docs/communication/REST_API.md). Les échanges internes sont détaillés dans les contrats [JMS](docs/communication/JMS_CONTRACT.md) et [gRPC](docs/communication/GRPC_CONTRACTS.md).
