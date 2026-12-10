# CMF Hub — module pour Nothing/CMF Watch Pro 2 (FMC App Loader)

Une app montre (`cmf-hub.wp2app`) à 3 onglets + une app Android qui l'installe :
- **Musique** : morceaux du téléphone joués sur le **haut-parleur de la montre**.
- **Dictaphone** : enregistre sur la montre, envoie au téléphone (`Enregistrements/CMFWatch/`, M4A ou WAV).
- **Point d'accès** : active/coupe le hotspot du téléphone, durée, Mo/Go partagés, appareils connectés, alerte/coupure par seuil.

## Installation
1. Installer `dist/cmf-hub.apk` (APK debug signé) sur le téléphone ; la montre doit déjà avoir le loader FMC.
2. Onglet Montre : connecter la montre. Apps → bouton **CMF Hub** → **Envoyer à la montre** (retour au cadran avant).
3. Point d'accès : installer **Shizuku** (activé par ADB sans root), puis « Autoriser Shizuku » dans la page CMF Hub.
4. Musique : « Autoriser l'accès à la musique ». Gardez le service de liaison actif (notification).

## Compilation
`python3 scripts/build_watch.py` (Rust `thumbv7em-none-eabi`, llvm-tools) → `dist/cmf-hub.wp2app` (≤128 Kio) ; `cd android && ./gradlew assembleDebug`. Protocole : `docs/protocol.md`.

## Limites honnêtes
- **Non testé sur une vraie montre/téléphone** (aucun matériel dans l'environnement de build).
- UI montre en LVGL natif (polices système Nothing/CMF, cartes arrondies, arcs circulaires ; fallback canvas si loader ancien).
- Hotspot : les commandes Shizuku varient selon le constructeur ; sinon la page réglages s'ouvre.
- « Streamer le son du téléphone » (MediaProjection) **non implémenté** ; la musique vient des fichiers locaux. Le débit BLE peut limiter la fluidité audio.
- Code vendoré sous MIT : cmf-wp2-app (SDK) et FMC Companion (`LICENSE.companion`).
