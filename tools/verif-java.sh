#!/bin/sh
# Vérification de la syntaxe Java sans le SDK Android, avant de pousser.
# javac ne connaît ni android.* ni org.json ici : on jette donc les erreurs de symboles manquants et on ne garde
# que les erreurs de syntaxe, celles qui font perdre un aller-retour complet d'intégration continue.
# Usage : sh tools/verif-java.sh
cd "$(dirname "$0")/.." || exit 1
sortie=$(javac -d "${TMPDIR:-/tmp}/verif-java" android/app/src/main/java/tv/neru/cortege/*.java 2>&1 \
  | grep "error:" | grep -vE "package [a-z.]+ does not exist|cannot find symbol")
if [ -n "$sortie" ]; then echo "$sortie"; echo "Syntaxe Java : erreurs ci-dessus."; exit 1; fi
echo "Syntaxe Java : rien à signaler (les symboles Android, eux, ne sont vérifiés que par la compilation réelle)."
