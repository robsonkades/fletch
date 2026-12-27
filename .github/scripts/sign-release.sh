#!/usr/bin/env bash
# Sign an allowlisted set of already-verified files on the publishing runner.
set -euo pipefail
jar_dir=$1
: "${RELEASE_GPG_PRIVATE_KEY:?}" "${RELEASE_GPG_PASSPHRASE:?}"
bundle=$(mktemp -d)
export GNUPGHOME
GNUPGHOME=$(mktemp -d)
trap 'gpgconf --kill gpg-agent; rm -rf -- "$GNUPGHOME" "$bundle"' EXIT
printf '%s' "$RELEASE_GPG_PRIVATE_KEY" | gpg --batch --import
unset RELEASE_GPG_PRIVATE_KEY

base="fletch-$VERSION"
dest="$bundle/io/github/robsonkades/fletch/$VERSION"
mkdir -p "$dest"
cp pom.xml "$dest/$base.pom"
cp "$jar_dir/$base.jar" "$jar_dir/$base-sources.jar" "$jar_dir/$base-javadoc.jar" "$dest/"
for file in "$dest"/*; do
  printf '%s\n' "$RELEASE_GPG_PASSPHRASE" | gpg --batch --pinentry-mode loopback \
    --passphrase-fd 0 --armor --detach-sign "$file"
  for algorithm in md5 sha1 sha256 sha512; do
    "${algorithm}sum" "$file" | cut -d ' ' -f 1 > "$file.$algorithm"
  done
done
cp "$dest"/*.jar.asc "$jar_dir/"
(cd "$bundle" && python3 -m zipfile -c "$RUNNER_TEMP/central-bundle.zip" io)
