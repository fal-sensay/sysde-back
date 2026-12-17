# SysDE mobile — tout ce qu'on sait (état au 18/11/2026)

Document destiné à Claude Code (et à toute personne qui reprend le back ou le mobile). Il regroupe : les décisions, l'état réel du code Flutter (`D:\projet_sysde\sysde-mobile`, lu le 18/11/2026), ce que le back doit fournir, et ce qui reste ouvert. Sources : `docs/mobile-reference-back.md`, `docs/decisions-back.md`, `docs/endpoints-back.md`, `docs/planning-v10.md`, `docs/cahier-des-charges-partie1.md`, le projet « socle-back-et-persistance-mobile » (12/11/2026) et le code du mobile.
Légende : **[décidé]** validé par le propriétaire ou le client · **[code]** constaté dans le code · **[proposé]** suggestion non validée · **[ouvert]** à trancher.

## 1. Rôle et utilisateurs
- Application **terrain hors ligne** pour l'encadrement technique de l'hévéa (Côte d'Ivoire). Flutter (Dart), **Android en priorité**, cible principale : **tablettes 8 pouces** ; s'adapte aux téléphones (trois largeurs : < 600 dp, 600–840 dp, > 840 dp) [décidé].
- Utilisateurs : profils de terrain **CF** (contrôleur de saignée), **CO** (contrôleur ordinaire), **FS** (formateur de saignée), **MO** (moniteur), **ES** (équipe spéciale). Le chef secteur (CS) et la secrétaire (SE) utilisent surtout le web ; leur rôle sur le mobile est **[ouvert]**.
- Les comptes sont créés par l'organisation : **pas d'inscription sur le mobile** [décidé]. Connexion par **matricule** (`ACRONYME-NUMERO`, ex. `SAPH-00348`) + mot de passe, en ligne la première fois, ensuite usage hors ligne [décidé].
- Volumétrie : ~950 techniciens, 5 000 activités par heure ouvrée, 5 000 connexions simultanées (pics de synchronisation) ; référence photos : 5 photos de 1,5 Mo par activité (~37 Go en heure de pointe) [décidé, dimensionnement à fournir].
- Un compte désactivé garde un **droit d'envoi seul** pendant 30 jours (paramètre `compte.delai_synchronisation_jours`) pour synchroniser ses saisies ; elles restent attribuées à l'ancien compte [décidé] (fonction SQL `iam.compte_peut_synchroniser`).

## 2. Architecture du mobile
- **Hors ligne d'abord** : la base locale est la source de lecture de l'écran ; le réseau ne sert qu'à synchroniser. Couches : `core/` (thème, mise en page adaptative, routeur, widgets), `domain/` (modèles purs et règles de calcul identiques au web), `data/` (démo puis base locale + API), `features/` (auth, home, planning, map, plantation, settings, sync) [code].
- Paquets actuels (`pubspec.yaml`) [code] : `flutter_riverpod` (état), `go_router`, `flutter_map` + `latlong2`, `geolocator`, `flutter_compass`, `sqlite3` + `sqlite3_flutter_libs`, `path_provider`, `intl`, `flutter_localizations`. Versions « any » provisoires. Police **Montserrat** embarquée (aucun téléchargement).
- **Pas encore présents** : `dio` (HTTP), `flutter_secure_storage` (jetons), `uuid` (v7 hors ligne), `workmanager` (synchro en arrière-plan), `connectivity_plus`, caméra/`image_picker`, localisation `.arb`.
- **Persistance** [code] : SQLite écrite à la main (pas de Drift : la génération de code n'a pas pu être vérifiée), migrations numérotées par `PRAGMA user_version`. Tables v1 : `control` (clé `activité/participant`, JSON), `report` (rapports faits), `outbox` (file d'envoi : `id`, `kind`, `payload`, `created_at`, `attempts`, `last_error`, `sent_at`). Au démarrage, `main.dart` relit les saisies et les injecte dans les providers. Chaque saisie est écrite en base **et** mise en file d'envoi dans la **même transaction**.
- **Pas encore persistés** : activités, participants, plantations, contours (données de démonstration en mémoire), brouillons de plantation, profil, date de dernière synchro. **Aucun appel réseau** : la file se remplit, rien ne la vide.
- État du code : écrit **sans compilateur Dart** ; le premier `flutter analyze`/`flutter test` peut signaler des corrections. Tests présents : règles de calcul, persistance des contrôles, coque adaptative (téléphone/tablette).

## 3. Écrans et parcours [code]
Routes (go_router) : `/` accueil/splash, `/connexion`, `/accueil`, `/activite/{formation|visite|rencontre}/{type}`, `/activite/programme`, `/fiche/:id`, `/action/:id` (+ `presence`, `controle`), `/carte`, `/plantation/nouvelle`, `/parametres` (+ `planning`, `profil`), écran de synchronisation.
- **Accueil** : « tâches du jour » (en retard du plus ancien au plus récent, puis prévues aujourd'hui, toutes catégories, hors activités déjà faites ; les anomalies n'en font pas partie), progression du mois par catégorie.
- **Catégories et types** :
  - Formation : `initial` (formation initiale), `inSitu` (perfectionnement), `postControl` (suivi post-perfectionnement, slug `controle`), `recycling` (recyclage des saigneurs).
  - Visite : `plantation`, `intervention`, `conformity` (conformité), `orchard` (**découverte du verger**, page `orchard_discovery_page`).
  - Rencontre : `outreachGroup` (groupe de vulgarisation), `conference` (conférence thématique), `studyTrip` (voyage d'étude), `fair` (**foire**, avec contrôle ; **n'existe pas dans le programme d'activité du client** [ouvert]).
- **Parcours d'une activité** : *liste de présence → contrôle → rapport*. Le contrôle s'ouvre quand **tous les participants sont pointés** ; le rapport s'ouvre quand **tous les présents sont évalués**. **Sans contrôle** : groupe de vulgarisation, conférence, voyage d'étude (présence puis rapport) [code, `VisitProgress`, `MeetingType.hasControl`].
- **Contrôle** : un absent n'est pas évalué ; un présent est noté sur **5 critères** (consommation, profondeur, pente, blessures, propreté) en **bon / moyen / mauvais**. **Conformité** : en plus, appréciation globale (conforme / non conforme) ; **commentaire obligatoire si non conforme**.
- **Statuts affichés** : Terminée (réalisée), En retard (non réalisée et date passée), En attente (non réalisée et date à venir). Règles de taux identiques au web : taux = réalisées / prévues ; **À jour ≥ 90 %**, **Léger retard ≥ 75 %**, sinon **En retard**.
- **Durées** : formation initiale 20 jours, recyclage 3 jours, tout le reste **1 jour** (foire : 1 jour par défaut, non confirmé). Le back doit refuser une ligne dont `endDate` dépasse la durée ; une visite se fait en 1 jour (règle déjà en base).
- **Carte** : fonds OSM/Esri/Sentinel, position GPS (précision, cap boussole), plantations relevées. Les contours de secteur et de lot sont de la démonstration : le serveur devra les fournir (**GeoJSON, WGS 84**).
- **Nouvelle plantation** (`/plantation/nouvelle`) : l'agent **relève le contour d'une plantation** (points GPS, surface en hectares calculée sur l'appareil), enregistré en brouillon en attente de synchronisation. ⚠ **[ouvert]** : les plantations viennent d'une base externe en lecture seule et le back ne crée jamais de plantation ; où ce relevé est-il envoyé ? (base externe via son API ? file de validation SysDE ?).
- **Mise à jour du planning** (`/parametres/planning`) : 4 étapes (connexion, téléchargement du planning validé, comparaison avec la base locale, enregistrement), puis liste des changements ajoutés / modifiés / retirés.
- **Synchronisation** : l'écran `sync_page` s'appuie sur `pendingUploadsProvider` (activités terminées non envoyées), `lastSyncProvider` (date de dernière synchro) et `ActivityUploader` (envoi simulé, 800 ms) ; le contenu détaillé de l'écran n'a pas été relu. Photos : un écran `photo_sheet_page` existe (contenu non relu).
- Le profil affiché (`UserProfile`) : nom, matricule, rôle, opérateur, secteur, lot, sections, téléphone, e-mail — en démonstration ; viendra du serveur à la connexion et restera lisible hors ligne.

## 4. Ce que le back fournit déjà (module 1, à vérifier par `mvn verify`)
- `POST /auth/login` `{matricule,password}` → `{token, expiresAt, mustChangePassword, user, refreshToken, refreshExpiresAt}` ; `user` : `accountId, matricule, reference, firstNames, lastName, email, profile, profileLabel, administrator, operator{id,acronym,name}, permissions[]` (le **secteur** n'est pas encore renvoyé : il viendra des affectations).
- `POST /auth/refresh` `{refreshToken}` (public ; **rotation** : chaque jeton ne sert qu'une fois, la réutilisation coupe la famille) · `POST /auth/logout` · `GET /auth/moi` · `POST /auth/mot-de-passe` (10 caractères, une majuscule, une minuscule, un chiffre).
- Erreurs RFC 9457 avec `code` et `message` ; pagination `page,size,sort` ; verrouillage 15 min après 5 échecs (423).
- Jeton d'accès 8 h aujourd'hui (à ramener à 15 min quand le mobile rafraîchit). Limite connue : si la réponse d'un `/auth/refresh` est perdue (réseau), le jeton est réutilisé et la famille coupée → reconnexion. **[ouvert]** : délai de grâce pour le mobile ?

## 5. Ce que le back doit encore fournir pour le mobile [proposé, à valider]
1. **Descente (serveur → téléphone)** : planning annuel du collaborateur (lignes : période, activité, lot/section, plantation pour une visite ; états BROUILLON / SOUMIS / VALIDE / REJETE avec motif), référentiel (activités autorisées pour le profil avec fréquence et durée, critères d'évaluation, lots, sections, groupes de vulgarisation, plantations affectées, participants), contours GeoJSON, notifications. Chargement incrémental par date de modification (`?depuis=`), pagination.
2. **Montée (téléphone → serveur)** : `POST /synchronisation` recevant la file d'envoi, **idempotent**, réponse message par message (accepté / doublon / conflit / refusé). Photos en différé (stockage objet MinIO, envoi séparé par URL signée ou téléversement par morceaux).
3. **Idempotence** : identifiants **UUID v7** générés par l'appareil (colonnes `id` de la base ; défaut `util.uuid_v7()` mais acceptent une valeur fournie).
4. **Conflits** : règle proposée — **le terrain gagne** pour les saisies (présences, contrôles, rapports), **le serveur gagne** pour le planning et les référentiels ; contrôle de version par numéro de révision/ETag (colonne `version`), 409 en cas de conflit.
5. **Traçabilité (TRA-05)** : pour les saisies hors ligne, garder la **date réelle de l'action** et la **date de synchronisation**.
6. Anomalies (« à vérifier » : position hors secteur, durée courte, doublon, sans géolocalisation) : **qui les calcule (mobile ou back) reste ouvert**, ainsi que le seuil de « durée courte », la règle « hors secteur » et la définition d'un doublon.
7. Rapport mensuel par opérateur : origine à définir. Contenu du **rapport d'activité** lui-même : écran à définir.

## 6. File d'envoi : messages actuels du mobile [code] (à implémenter côté back)
Identifiant stable par saisie : une modification répétée avant la synchro ne laisse **qu'un** message (dernier état) ; le serveur applique en **upsert**.
| `kind` | `id` | Charge utile |
| --- | --- | --- |
| `control.upsert` | `control:<activityId>/<participantId>` | `{ activityId, participantId, attendance ("present"\|"absent"\|null), ratings { consumption\|depth\|slope\|wounds\|cleanliness : "good"\|"average"\|"poor" }, verdict ("compliant"\|"nonCompliant"\|null), comment }` |
| `report.done` | `report:<activityId>` | `{ activityId, doneAt (ms epoch UTC) }` |
Correspondance avec la base (V10, schéma `planning`) : `presence` (par participant et par jour), `evaluation` (niveau BON/MOYEN/MAUVAIS par critère), `appreciation` (CONFORME/NON_CONFORME + commentaire), `realisation` (EN_COURS/TERMINEE, début/fin, latitude, longitude, précision en mètres, observations — GPS en décimaux), `rapport`. Les valeurs côté mobile sont en anglais (`good`, `compliant`…) ; la base est en français (`BON`, `CONFORME`) : prévoir la traduction à l'entrée de l'API.

## 7. Écarts entre le mobile et le programme d'activité (V10)
- « Foire » existe au mobile (avec contrôle), **absente du programme** ; « Découverte du verger » (non planifiable, spontanée, géolocalisation) est maintenant présente au mobile (`orchard`).
- Le mobile fixe les durées en dur (20 j / 3 j / 1 j) ; en base elles sont dans `planning.activite.duree_jours`. Le mobile devra les lire du référentiel.
- Fréquences (nombre de séances par période, par plantation / saigneur / moniteur / groupe, seuils 25 et 50 ha) : portées par `planning.activite_profil` ; qui les contrôle (front web, back, mobile) **[ouvert]**.
- Perfectionnement : MO et CF. Suivi post-perfectionnement : CF, mensuel, 1 saigneur tiré au hasard par moniteur (règle en texte, non codée).
- Définition d'un « saigneur défaillant » (moins de 3 critères maîtrisés) : non codée.
- Participants (saigneurs, planteurs) : tenus dans SysDE (`planning.participant`) avec une référence externe facultative ; à corriger si ces personnes viennent de la base externe.

## 8. Plantations (rappel) [décidé le 14/11/2026]
Base externe en lecture seule via l'API d'un tiers (contrat provisoire, simulateur de test à écrire). SysDE ne stocke que `referentiel.affectation_plantation` (référence + lot + section + dates). Le chef secteur affecte les plantations aux sections (web). Le mobile reçoit **les plantations affectées** à l'agent.

## 9. Identité visuelle (mobile)
Jetons du web transposés en `ThemeData` Material 3 (`core/theme/tokens.dart`, **aucune couleur codée en dur dans les widgets** : utiliser les jetons). Vert marque `#0c7a48`, action `#138553 → #0c7a48`, vert foncé `#0f3d28`, vert clair `#dff3e6` / `#c9f0d8`, fond `#f4f7f5`, texte `#0e1a14` / `#5b6b62`, bordure `#e6ece8`, avertissement `#fdf1d6` / `#8a5d06`, rouge `#fde8e8` / `#b42318`. Catégories : Visite vert `#0c7a48`, Formation menthe `#34c38f`, Rencontre violet `#6d4fd1` (violet réservé aux données). Police Montserrat. Logo : tronc d'hévéa saigné entouré de deux arbres, bordure verte arrondie (`public/images/logo.png` du front). Maquette Design « SysDE Mobile » : https://claude.ai/artifact/GuN37PNfdTBzQn5s4zLhuc (6 écrans, version téléphone ; version tablette à dessiner).

## 10. Reste à faire (ordre proposé)
1. **Back** : `mvn verify` vert, puis module 2 (référentiels), comptes, planning, réalisations, puis **API mobile** (descente du planning/référentiel, `POST /synchronisation`, photos).
2. **Mobile** : `flutter pub get`, `flutter analyze`, `flutter test` ; écran de connexion branché sur `/auth/login` ; stockage des jetons (`flutter_secure_storage`) et rafraîchissement ; client HTTP (`dio`, intercepteur de jeton) ; vidage de la file d'envoi (idempotent, reprise sur coupure) ; persistance des activités/participants/plantations/contours dans SQLite ; descente du planning ; photos en différé ; synchro en arrière-plan.
3. **À tester tôt (risque)** : 500 activités et 50 photos en attente sur une tablette d'entrée de gamme.
4. **À trancher avec le client** : rôle du CS et de la SE sur le mobile ; taille/nombre de photos, fréquence du GPS ; format et contenu du rapport ; type « foire » ; sort du relevé de nouvelle plantation ; calcul des anomalies ; règles de fréquence.
