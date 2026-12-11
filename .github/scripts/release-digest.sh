#!/usr/bin/env bash
# Bind the three core jars and all source version changes to the verified build.
set -euo pipefail
jar_dir=$1
{
  sha256sum pom.xml codegen/pom.xml codegen/generator/pom.xml codegen/example/pom.xml
  cd "$jar_dir"
  sha256sum "fletch-$VERSION.jar" "fletch-$VERSION-sources.jar" "fletch-$VERSION-javadoc.jar"
} | sha256sum | cut -d ' ' -f 1
