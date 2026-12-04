# Retouche vidéo-à-vidéo VACE — conception isolée

> État : conception uniquement. Aucun Space n'est déployé, aucune vidéo n'est téléversée et aucune inférence GPU n'est lancée.

## Objectif fonctionnel

Transformer les pixels d'une vidéo existante tout en conservant autant que possible ses plans, son cadrage, ses mouvements, son rythme et sa bande-son. Cas de validation initial : retirer barbe et moustache d'un homme, vieillir légèrement les personnages et habiller la femme d'une robe.

Ce besoin est distinct :
- de l'animation image-vers-vidéo utilisée par les histoires TikTok ;
- de la création d'une nouvelle histoire à partir d'un prompt ;
- d'un montage qui ne ferait que couper les plans, changer la voix ou ajouter des sous-titres.

## Isolation obligatoire du quota

Le compte Hugging Face ZeroGPU actuellement configuré dans JARVIS est déjà utilisé par :
1. `HfImage.kt` pour les images de secours ;
2. `VideoGen.kt` pour animer les plans des histoires.

Le quota ZeroGPU est partagé au niveau du compte et non séparé par Space. Déployer un deuxième Space sur ce même compte ne crée donc pas de quota supplémentaire.

**Règle de sécurité : le moteur VACE ne doit jamais utiliser les jetons présents dans `HfJetons.tous(app)`, ni appeler `HfJetons.avec(app)`.** Cela interdit également la rotation automatique vers les jetons secondaires des histoires.

Pour garantir que la retouche ne prélève rien sur le quota des histoires, VACE devra utiliser un compte Hugging Face distinct, avec son propre jeton et son propre quota ZeroGPU. Tant que ce compte séparé n'est pas configuré et vérifié, la fonction reste désactivée. Ne pas remplacer cette règle par une simple réserve calculée sur le compte partagé : une réserve ne peut pas garantir la priorité des histoires en cas d'utilisation concurrente ou ultérieure.

Aucun crédit prépayé, dépassement payant ou fournisseur vidéo payant ne doit être activé. Toute erreur de quota, de facturation, d'identité du compte ou de lecture du quota doit bloquer le traitement avant l'envoi du fichier.

## Architecture proposée

### Space personnel VACE

- Space Gradio personnel, privé si la configuration ZeroGPU le permet effectivement ; ne pas promettre la confidentialité avant vérification des réglages et de la politique de rétention.
- Wan2.1-VACE (modèle open source Apache-2.0) pour le traitement vidéo-à-vidéo / masked video-to-video.
- Dépendances et versions verrouillées ; chargement du modèle uniquement à la demande.
- Endpoint documenté et versionné, avec identifiant de tâche, progression et résultat MP4.
- Nettoyage des fichiers temporaires à la fin, y compris en cas d'erreur ; limites de taille, durée et résolution.
- Aucun appel à un service payant en secours.

### Pipeline de retouche

1. Vérifier le format, la durée, la résolution et la piste audio de la vidéo source.
2. Détecter les changements de plan et découper en segments courts compatibles avec le modèle.
3. Détecter et suivre les personnages ; produire des masques distincts pour visage/barbe et vêtements.
4. Préparer une référence d'apparence cohérente pour chaque personnage (visage rasé, âge souhaité, robe).
5. Exécuter VACE sur les segments en conservant le mouvement et le décor autant que le modèle le permet.
6. Contrôler la cohérence temporelle et la présence des modifications demandées ; rejeter un segment si la transformation n'est pas réellement visible.
7. Réassembler les segments, restaurer la piste audio originale et préserver la cadence / le ratio autant que possible.
8. Comparer source et résultat et afficher explicitement les éventuelles limites ; ne jamais annoncer un succès si les critères visuels ne sont pas remplis.

## Contrat Android envisagé

- Nouveau service séparé, par exemple `VideoToVideoVace.kt`, appelé uniquement pour une demande explicite de retouche d'une vidéo existante.
- Réglage/secret distinct : jeton VACE dédié. Ne jamais lire ou réutiliser le jeton du moteur d'histoires.
- Vérification préalable de l'identité du compte et du quota du compte VACE dédié.
- Envoi du fichier seulement après validation du quota et consentement de l'utilisateur pour ce transfert.
- Pas de fallback vers `VideoGen`, `HfImage`, Gemini vidéo, fal.ai, Dreamina, Flow ou tout autre service.
- Le moteur d'histoires TikTok et ses appels actuels restent inchangés.

## Tests bloquants avant activation

- Le compte VACE est différent de tous les comptes utilisés par le moteur d'histoires.
- Aucun chemin VACE ne peut appeler `HfJetons.avec` ou `HfJetons.tous`.
- Compte absent, jeton invalide, quota inconnu, quota insuffisant, over-quota ou Space indisponible : arrêt avant téléversement.
- Vérifier que les chemins histoires continuent d'utiliser leurs jetons actuels sans modification.
- Test d'intégration sur un court extrait non sensible, seulement après configuration explicite du compte séparé et validation des conditions de confidentialité.
- Contrôler le MP4 final : barbe/moustache effectivement retirées, robe effectivement présente, âge visiblement ajusté, scènes et audio conservés.
- CI Android et tests automatisés réussis avant toute proposition de fusion.

## Décision de déploiement

Ne pas activer VACE sur le compte ZeroGPU partagé avec les histoires. La prochaine étape de configuration nécessite un compte Hugging Face séparé, dédié à VACE. Tant qu'il n'existe pas, continuer uniquement le développement hors GPU et garder la fonction désactivée.
