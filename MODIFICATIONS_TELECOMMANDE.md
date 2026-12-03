# Modifications : télécommande et timeshift

Branche `timeshift-remote`, basée sur le commit `374d263` du dépôt d'origine.

## Comportement de la télécommande (mode d'affichage « moderne » sur TV)

| Touche, pendant la lecture d'une chaîne | Effet |
|---|---|
| OK, haut, bas | Affiche la barre de boutons (play/pause sélectionné) et la barre de temps. **Pas de cartes de chaînes.** |
| Gauche / droite | Affiche le menu avec la **barre de temps sélectionnée** et déplace le curseur dans le buffer. |
| CH+ / CH− | Change de chaîne (inchangé). |
| OK maintenu | Liste complète des chaînes (inchangé). |

Dans le menu, de haut en bas :

1. **Cartes des chaînes** : visibles seulement quand on monte jusqu'à cette ligne. Gauche/droite pour parcourir, OK pour changer de chaîne, OK maintenu pour les options de la chaîne. En redescendant, les cartes disparaissent.
2. **Barre de temps** : un cercle au bout de la partie verte, mis en surbrillance quand la barre est sélectionnée.
   - Gauche/droite déplacent le curseur tout de suite. Le saut n'est envoyé au serveur qu'après une courte pause dans les appuis, en une seule fois. OK saute tout de suite.
   - Maintenir la touche accélère le déplacement.
   - RETOUR annule un déplacement en cours.
3. **Barre de boutons** : Guide, Audio, **Play/Pause** (mis en surbrillance quand il est sélectionné : anneau blanc et agrandissement), Sous-titres, Plus.
   - Les boutons ⏮/⏭ (chaîne précédente/suivante) et ±30 s ont été supprimés.

Haut/bas/gauche/droite ne changent **jamais** de chaîne directement. En mode « classique », haut/bas ne zappent plus non plus, et gauche/droite font un pas dans le timeshift.

## Timeshift

- **Actif dès le lancement de la chaîne** (réglable). On peut revenir en arrière sans mettre en pause d'abord.
- **Côté serveur Tvheadend** (*Configuration → Enregistrement → Timeshift*) :
  - **ne pas** cocher « On-demand », sinon le serveur ne remplit le buffer qu'après une pause ;
  - pour des sauts plus rapides, activer « Use RAM » avec une taille suffisante.

## Saut propre (méthode par défaut)

Chaque saut repart de zéro, pour que la navigation reste fiable quel que soit le nombre de sauts :

1. L'application jette tout ce qui reste de l'ancienne position. S'il y a plusieurs sauts en attente, elle attend que le serveur les ait **tous** confirmés.
2. Elle ouvre un **nouveau** flux vers le lecteur (libVLC), avec un multiplexeur neuf qui commence sur une image clé.
3. Le lecteur charge ce nouveau média : horloge et décodeurs remis à zéro. Rien ne peut donc dériver d'un saut à l'autre.
4. L'ancien flux n'est fermé qu'une fois le lecteur arrêté, pour éviter qu'il soit pris pour une fin de flux, ce qui déclencherait une reconnexion.

L'ancienne méthode, qui garde le même média en réécrivant les horodatages, reste disponible : décochez « Saut propre » dans les paramètres. Elle est expérimentale et peut provoquer des gels d'image après plusieurs sauts.

## Réduction de l'attente lors des sauts

1. **Curseur instantané** : un seul saut envoyé par série d'appuis.
2. **Vidage au saut** : les données de l'ancienne position encore en attente dans l'application sont jetées au lieu d'être jouées. On attend la confirmation du serveur (`subscriptionSkip`), puis une image clé.
3. **Recalage de l'horodatage** à chaque saut, y compris les petits sauts.
4. **Tampon du lecteur réduit** sur le timeshift : 0,8 s par défaut au lieu de 1,5 à 2,2 s.

## Nouveaux réglages

Dans *Paramètres*, sous « Timeshift » (connexion HTSP uniquement) :

- Timeshift dès le lancement de la chaîne (activé par défaut)
- Pas de navigation : 5, 10 (par défaut), 15, 30 ou 60 s
- Délai avant le saut : 300, 600 (par défaut) ou 1000 ms
- Tampon du lecteur (timeshift) : comme le tampon réseau, réduit 0,8 s (par défaut), ou minimal 0,4 s
- Saut propre (activé par défaut)
- Vider les anciennes données au saut (mode continu uniquement) (activé par défaut ; à désactiver si les sauts provoquent des défauts d'image)
- Journal des temps de saut (désactivé par défaut). Il écrit dans le journal de diagnostic (*Paramètres → À propos*) la durée de chaque étape d'un saut : touche, envoi, confirmation du serveur, premières données, image.

## Ce qui a été vérifié et ce qui reste à tester

- **Module partagé (`shared`)** : compilé, et tous les tests du multiplexeur et du format HTSP passent, plus un nouveau test pour les petits sauts.
- **Module Android** : **pas compilé** dans l'environnement où les modifications ont été faites, faute d'accès aux dépôts Google. Le code a été vérifié syntaxiquement et relu. Il faut le compiler sur le PC et corriger les éventuelles erreurs de compilation restantes.
- **Point à vérifier sur la box** : que le serveur envoie bien la confirmation `subscriptionSkip`. Le journal des temps de saut affiche « confirmed » ; s'il affiche « timeout », c'est le délai de secours de 2 s qui s'applique.

## Compiler sur le PC

```
gradlew.bat :androidApp:assembleRelease -PuniversalApk
```

Sans fichier `keystore.properties`, l'APK release est signé avec la clé de debug de la machine (clé de test). Il se trouve ensuite dans `androidApp/build/outputs/apk/release/`.
