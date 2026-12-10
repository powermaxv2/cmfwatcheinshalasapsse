# Protocole CMF Hub (montre ↔ téléphone)

Messages K de 1 à 128 octets : `'C' 'H' cmd corps` (entiers little-endian). Implémentations : `watch/crates/cmf-hub/src/logic.rs` et `android/app/src/main/java/tools/fmc/companion/hub/HubCodec.kt`.

| cmd | sens | corps |
|---|---|---|
| 0x01 HELLO | M→T | ver |
| 0x10 LIST_REQ | M→T | off u16 |
| 0x11 PLAY | M→T | idx u16 |
| 0x12 CTRL | M→T | 0 pause, 1 suivant, 2 précédent, 3 stop, 4 capture |
| 0x14 CREDIT | M→T | consommés u16, place u8 |
| 0x18 ITEM | T→M | idx u16, total u16, titre |
| 0x19 OPEN | T→M | mode u8, titre |
| 0x1A ADPCM | T→M | seq u16, bloc IMA-ADPCM 10,67 kHz (3 o d'en-tête + 120 o) |
| 0x1B CLOSE / 0x1C STATE | T→M | — / état u8 + titre |
| 0x20 REC_META | M→T | id u16, secs u16, octets u32, crc u32 |
| 0x21 REC_CHUNK | M→T | id u16, offset u32, données ≤110 |
| 0x22 REC_END | M→T | id u16, total u32, crc32 u32 |
| 0x28 REC_ACK | T→M | id u16, next u32, statut (0 ok, 1 enregistré, 2 reprendre à next, 3 erreur) |
| 0x30 HS_REQ / 0x31 HS_TOGGLE | M→T | page / 0 off, 1 on, 2 bascule |
| 0x38 HS_STATE | T→M | actif, backend, nb clients, durée s u32, ko u32, limite ko u32, limite s u32, alerte (20 o) |
| 0x39 HS_CLIENT | T→M | idx, total, durée s u32, nom |
