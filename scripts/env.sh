# Workspace environment for the 1BRC run (source this).
export JAVA_HOME=${JAVA_HOME:-}
export PATH="$JAVA_HOME/bin:$PATH"
unset JAVA_TOOL_OPTIONS
# This pod has a 1.6 GiB memory cgroup; the default 1 GiB compressed class space
# reservation fails at VM start, so the two reservations are capped explicitly.
export JOPTS="-XX:CompressedClassSpaceSize=64m -XX:ReservedCodeCacheSize=64m"
export JAVAC_OPTS="-J-XX:CompressedClassSpaceSize=64m -J-XX:ReservedCodeCacheSize=64m"
# Soft address-space limit in this pod is 1.5 GiB (hard limit unlimited); raise it so
# the 765 MB 50M-row dataset can be mapped.
ulimit -v unlimited 2>/dev/null
