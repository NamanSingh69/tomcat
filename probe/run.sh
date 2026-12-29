cd "$GITHUB_WORKSPACE"
CP="output/build/lib/*:output/build/bin/tomcat-juli.jar"
mkdir -p "pc-$1" && javac -proc:none -cp "$CP" -d "pc-$1" probe/Probe.java 2>&1 | grep -v "^Note"
n=0
trial() {
  n=$((n + 1))
  mkdir -p "work-$1-$n/a" "work-$1-$n/b"
  timeout 150 java -cp "pc-$1:$CP" Probe "$PWD/work-$1-$n/a" "$PWD/work-$1-$n/b" released "$2" "$3" 1500 2> "run-$1-$n.err" | sed "s/^/RESULT $1 $n /"
  echo "STATUS $1 $n java=${PIPESTATUS[0]}"; grep -vE "^WARNING|^\s*$" "run-$1-$n.err" | tail -25 | sed "s/^/ERR $1 $n /"
}
for size in 200 20; do for i in 1 2 3 4; do trial "$1" concurrent $size; done; done
trial "$1" sequential 200
