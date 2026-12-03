# Web Client — Spécification technique

Version 1.0 · Distributed Video Processing Platform · V1

Références : [projet](../PROJECT_SPECIFICATION.md), [structure](../PROJECT_STRUCTURE.md), [REST API](../communication/REST_API.md), [HTTP Module](../main-server/HTTP_MODULE.md).

## 1. Objectif et technologies

SPA React + Vite en JavaScript, CSS natif, API navigateur `fetch()`. Versions exactes dans PROJECT_STRUCTURE.md. Pas de TypeScript, Redux, Axios, framework CSS ni serveur Node.js en production. Vite sert la SPA en développement et relaie `/api/` vers le Main Server. Le build `dist/` est servi par le Main Server sur la même origine.

Interface simple, responsive et ergonomique, libellés anglais proposés pour cohérence avec les identifiants du projet. Aucune inscription, suppression de vidéo, prévisualisation vidéo avec seek ni historique complet de jobs en V1. Le serveur reste l'autorité sur les sessions, les permissions et les états des traitements.

## 2. Organisation proposée

```text
web-client/src/
├── main.jsx
├── App.jsx
├── api/
│   ├── apiClient.js
│   ├── userApi.js
│   └── videoApi.js
├── pages/
│   ├── LoginPage.jsx
│   ├── VideosPage.jsx
│   └── ProfilePage.jsx
├── components/
│   ├── Navbar.jsx
│   ├── UploadForm.jsx
│   ├── VideoCard.jsx
│   ├── ResizeForm.jsx
│   ├── ProcessingStatus.jsx
│   └── DownloadLink.jsx
├── hooks/
│   └── useVideos.js
└── styles/
    └── app.css
```

Navigation interne par état React (ou URL hash simple), sans dépendance de routing supplémentaire. `App` possède l'état session/utilisateur et la page courante ; `VideosPage` utilise `useVideos`. Les composants reçoivent les données et callbacks par props. Pas de stockage des tokens dans JavaScript, localStorage ou sessionStorage.

## 3. Pages et interactions

| Page | Contenu |
|---|---|
| Login | Username, password, submit, message d'erreur générique |
| Videos | Upload, liste des vidéos, métadonnées, miniature, traitements et téléchargements |
| Profile | Nom, username, mot de passe facultatif, sauvegarde |
| Navigation | Videos, Profile, Logout (si connecté) |

Au chargement, appeler GET `/api/user`. Pendant la vérification, afficher un état d'attente ; si 401 afficher Login. Après login réussi, récupérer le profil puis les vidéos. Logout utilise DELETE `/api/logout`, efface l'état local uniquement après succès ou session déjà invalide. En cas de 401 sur une route privée, revenir au login et arrêter le polling. Une déconnexion n'annule pas les jobs.

`VideoCard` affiche nom, extension, dimensions, durée (si disponible), miniature après analyse et état d'analyse. Pour chaque resize : dimensions, état, progression et bouton Download si COMPLETED. Pour l'audio : état indépendant, bouton Extract si autorisé et Download si terminé. Indiquer FAILED avec un message lisible et proposer Retry pour resize/audio. Une analyse FAILED est affichée sans téléchargement ; réimportation en V1. Masquer ou désactiver les actions non autorisées (le backend vérifie toujours).

Le formulaire resize impose entiers positifs pairs, chacun strictement inférieur à la dimension originale ; signaler que les dimensions exactes peuvent déformer l'image. Empêcher une double soumission locale pendant la requête, mais laisser le serveur gérer les doublons durables. Les traitements de cibles différentes peuvent être demandés successivement sans attendre la fin du précédent.

## 4. Client API

`apiClient.js` centralise les appels JSON, les erreurs `{code,message}`, le traitement 401 et les réponses 204 (sans `response.json()`). `credentials: "same-origin"`, URL relatives ; ne pas lire le cookie HttpOnly. Aucun CORS ouvert, pas de JWT.

| Fonction | Route et méthode |
|---|---|
| `login` | POST `/api/login` |
| `logout` | DELETE `/api/logout` |
| `getUser` | GET `/api/user` |
| `updateUser` | PUT `/api/user` |
| `getVideos` | GET `/api/videos` |
| `uploadVideo` | POST `/api/upload-video` |
| `resizeVideo` | PUT `/api/video/resize` |
| `extractAudio` | PATCH `/api/video/extract-audio?videoId=...` |
| `getAssetUrl` | GET `/api/get-video-asset?...` |

Exemple upload direct (ne pas transformer en FormData) :

```javascript
export async function uploadVideo(file, signal) {
  const response = await fetch('/api/upload-video', {
    method: 'POST',
    credentials: 'same-origin',
    headers: {
      'Content-Type': 'application/octet-stream',
      'Filename': encodeURIComponent(file.name),
    },
    body: file,
    signal,
  });
  return parseApiResponse(response);
}
```

`parseApiResponse` est le helper commun à implémenter. Ne pas définir Content-Length manuellement (géré par le navigateur). Vérifier extension mov/mp4 et taille `0 < size <= 2147483648` côté client pour confort ; le serveur valide réellement. Ne pas lire le fichier dans un ArrayBuffer/base64. Afficher un spinner/état Uploading ; `fetch` ne fournit pas une progression d'upload standard portable, donc pas de faux pourcentage. Une fermeture du navigateur pendant l'upload peut interrompre le transfert ; une fois le job accepté, la fermeture n'annule plus son exécution.

Resize : JSON `{videoId,width,height}` ; extraction sans corps, query encodée. Succès 202 : relire la liste et continuer le suivi. 409 : afficher le conflit et rafraîchir. 503 (publication incertaine) : relire les vidéos avant nouvelle demande ; pas de retry automatique des mutations.

## 5. Suivi des traitements

`useVideos` charge la liste dès l'entrée dans VideosPage. Polling toutes les 2 s, avec un `setTimeout` reprogrammé après la fin de la requête pour éviter les chevauchements. Annuler par `AbortController` au démontage/logout ; ignorer les réponses anciennes. Si onglet masqué, suspendre ou ralentir le polling ; recharger dès son retour au premier plan. Après une mutation, rafraîchir immédiatement sans lancer deux polls parallèles. Ne pas bloquer toute l'interface durant un rafraîchissement.

L'état affiché est toujours celui de `/api/videos`. Les données en mémoire React ne constituent pas une base métier. Pas de WebSocket, SSE ou abonnement direct à JMS. Le pourcentage peut revenir à 0 lors d'une nouvelle tentative ; ne pas masquer ce changement. Afficher 100 % et Download seulement lorsque le statut est COMPLETED.

| Statut | Affichage proposé |
|---|---|
| NOT_REQUESTED | Action disponible si conditions réunies |
| QUEUED | Waiting for a worker |
| PROCESSING | Progress bar + pourcentage |
| COMPLETED | Done + Download si asset |
| FAILED | Error + Retry pour resize/audio |

En cas de panne réseau, conserver les dernières données visibles avec indication de connexion perdue, puis reprendre le polling. Les erreurs 401 réinitialisent la session locale. Limiter les annonces d'accessibilité aux changements d'état significatifs ; ne pas annoncer chaque pourcentage en permanence.

## 6. Assets et téléchargement

Construire l'URL avec `URLSearchParams` : videoId, type parmi original/thumbnail/audio/resize, dimensions seulement pour resize. Utiliser `<img src={url} ...>` pour la miniature et un lien `<a href={url}>Download</a>` pour les fichiers disponibles. Le navigateur gère le téléchargement grâce à Content-Disposition ; ne pas utiliser `fetch().blob()` sur une vidéo de 2 Gio. Pas de copie intégrale en mémoire JS, pas de token dans l'URL. Le cookie est envoyé sur la même origine. Une erreur lors d'un téléchargement natif peut afficher la réponse HTTP dans le navigateur ; ne pas promettre de progression applicative ou reprise automatique. HTTP Range hors V1.

## 7. Développement et validation

```javascript
// vite.config.js (extract)
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    strictPort: true,
    proxy: { '/api/': 'http://localhost:8080' },
  },
});
```

Configuration dev locale uniquement ; adapter l'origine autorisée côté Main Server si le frontend dev est accessible par LAN. En production, `npm run build` et servir `dist/` ; aucun proxy Vite ni serveur Node requis. Les URL restent relatives et le build est indépendant de l'adresse du backend.

Tests manuels : login invalide/valide, expiration/logout, modification de profil, liste vide, upload MOV/MP4, gros fichier, analyse en cours/échouée, deux resizes et audio, doublons, retour après fermeture du navigateur, erreur réseau, utilisateur distinct, téléchargement original/résultat et miniature. Vérifier ergonomie clavier, labels accessibles, responsive, absence de requêtes parallèles de polling et absence de secrets dans l'état local persistant.
