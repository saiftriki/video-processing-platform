# Démarrage local

Ce guide utilise Linux et un terminal ouvert à la racine du projet. Il lance les services dans quatre terminaux pour voir leurs messages et les arrêter facilement. Le script ne crée ni ne configure le broker Artemis.

## Prérequis

Installer Java 21, Maven 3.9, Node.js 22, npm, FFmpeg et FFprobe. Le projet utilise Artemis 2.53.0 ; son instance locale doit se trouver dans `runtime/artemis`, être configurée avec les files `video.jobs` et `video.jobs.dlq`, et refuser les connexions anonymes. Voir [DEPLOYMENT.md](../docs/DEPLOYMENT.md) pour la configuration du broker et les versions exactes.

Vérifier les outils :

```bash
java -version
mvn -version
node --version
npm --version
ffmpeg -version
ffprobe -version
```

## Compiler

Depuis la racine :

```bash
mvn clean verify
cd web-client
npm ci
npm run build
cd ..
```

Le Main Server sert ensuite le contenu de `web-client/dist`. Relancer le build du client après une modification de son code.

## Démarrer

Pour tout démarrer depuis la racine, utiliser `bash dev/services.sh all`. Les journaux sont dans `runtime/services/`. Pour arrêter ces services, utiliser `bash dev/services.sh stop`. Par défaut, un worker est lancé. Pour en lancer plusieurs, utiliser par exemple `bash dev/services.sh all --workers 2` (de 1 à 99). Chaque worker possède son identité, son dossier temporaire et son journal dans `runtime/services/`. La commande `stop` arrête tous les workers lancés par le script avant les autres services. Les workers sont contrôlés par leur présence, sans vérification de disponibilité JMS. Les configurations générées restent dans `runtime/services/`.

Pour lancer les services individuellement, ouvrir quatre terminaux à la racine et lancer, dans cet ordre :

```bash
bash dev/services.sh broker
```

Attendre le démarrage d'Artemis, puis dans un deuxième terminal :

```bash
bash dev/services.sh storage
```

Dans un troisième terminal :

```bash
bash dev/services.sh main
```

Saisir le nom et le mot de passe de l'utilisateur Artemis déjà créé. Au premier démarrage uniquement, saisir également deux noms d'utilisateur et mots de passe de démonstration pour l'application. Les mots de passe ne s'affichent pas lors de la saisie. Les comptes existants ne sont pas remplacés si l'on change les valeurs saisies plus tard.

Dans un quatrième terminal :

```bash
bash dev/services.sh worker
```

Saisir les mêmes identifiants Artemis. Ouvrir ensuite [http://localhost:8080](http://localhost:8080) et se connecter avec un des comptes de l'application, pas avec le compte Artemis. Les comptes utilisés lors des tests automatisés isolés n'ont pas été créés dans votre dossier `data`.

## Essayer l'application

1. Se connecter, choisir une vidéo MP4 ou MOV et lancer son upload. Des exemples sont disponibles dans `temp/videos` sur cette machine.
2. Attendre la fin de l'analyse, puis demander un redimensionnement et une extraction audio. Les dimensions doivent être positives, paires et strictement inférieures aux dimensions originales.
3. Fermer puis rouvrir l'onglet : les jobs continuent côté serveur. Vérifier leur état, puis télécharger les résultats terminés.
4. Se déconnecter et essayer le second compte pour vérifier que les vidéos restent propres à chaque utilisateur.

## Arrêter

Dans chaque terminal, appuyer sur `Ctrl+C` et attendre la fin de l'arrêt : d'abord le worker, puis le Main Server, le Storage Server et enfin Artemis. Les données restent dans `data/` et `storage/` ; ne pas les supprimer pour redémarrer.

Si le client Vite affiche `ECONNREFUSED 127.0.0.1:8080`, le Main Server n'est pas accessible : vérifier son terminal, puis le broker, le stockage et leurs identifiants. Pour développer l'interface avec `npm run dev`, ouvrir `http://localhost:5173` tout en laissant les services démarrés.

## Réinitialisation locale

Depuis la racine du projet, arrêter tous les workers, le Main Server, le Storage Server et Artemis, puis lancer :

```bash
python3 dev/reinitialiser.py
```

Choisir une opération, lire les chemins affichés et taper `SUPPRIMER` pour confirmer. Les options qui suppriment les vidéos effacent aussi les jobs, le stockage et **toutes les données persistantes du broker local**, y compris ses files. Les options 1 et 4 ont le même résultat : le prochain démarrage demandera deux nouveaux comptes. L'option 2 conserve les comptes et vidéos, mais déconnecte les utilisateurs.

Cet outil concerne uniquement la configuration locale par défaut : `data/`, `storage/` et `runtime/artemis/data/`. Ne pas l'utiliser avec des configurations personnalisées, des services distants ou des données à conserver. Sauvegarder au besoin avant utilisation. Il ne supprime jamais des jobs seuls : ils peuvent être liés aux vidéos ou aux messages Artemis.
