#!/usr/bin/env bash
# Export the runner Docker images into plain directories for the bwrap executor.
# Usage: export-rootfs.sh [dest_dir] [application.properties]
set -euo pipefail

DEST="${1:-/opt/runtime/rootfs}"
PROPS="${2:-/opt/runtime/application.properties}"

image_for() {
  local key=$1 default=$2 value=""
  [ -f "$PROPS" ] && value=$(grep -E "^runner\.image\.$key=" "$PROPS" | tail -1 | cut -d= -f2- || true)
  echo "${value:-$default}"
}

JAVA_FLAGS="-XX:TieredStopAtLevel=1 -XX:+UseSerialGC -Xshare:auto -XX:MaxRAMPercentage=60 -Xss512k -XX:MaxRAM=134217728"

train_java_cds() {
  local root=$1 envfile=$2 work
  work=$(mktemp -d)
  cat > "$work/Main.java" <<'JAVA'
import java.io.*;
import java.math.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.*;

public class Main {
    record Point(int x, int y) {}
    interface Shape { double area(); }
    static class Circle implements Shape { double r; Circle(double r) { this.r = r; } public double area() { return Math.PI * r * r; } }
    public static void main(String[] args) throws IOException {
        Scanner sc = new Scanner(System.in);
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        List<Integer> list = new ArrayList<>(List.of(5, 3, 8, 1));
        Collections.sort(list);
        Map<String, Integer> map = new HashMap<>();
        TreeMap<Integer, String> tree = new TreeMap<>();
        Deque<Integer> dq = new ArrayDeque<>();
        PriorityQueue<int[]> pq = new PriorityQueue<>((a, b) -> a[0] - b[0]);
        Set<Long> set = new HashSet<>(); LinkedList<String> ll = new LinkedList<>();
        for (int i = 0; i < 10; i++) { map.merge("k" + i % 3, i, Integer::sum); tree.put(i, "v" + i); dq.push(i); pq.add(new int[]{i}); set.add((long) i); ll.add("" + i); }
        int[] arr = {4, 2, 9}; Arrays.sort(arr); long[][] grid = new long[3][3];
        String joined = list.stream().map(String::valueOf).collect(Collectors.joining(","));
        int sum = IntStream.range(0, 10).filter(i -> i % 2 == 0).sum();
        Optional<String> first = ll.stream().filter(s -> s.startsWith("1")).findFirst();
        Function<Integer, Integer> sq = x -> x * x; BiFunction<Integer, Integer, Integer> add = Integer::sum;
        StringBuilder sb = new StringBuilder(); sb.append(joined).reverse();
        BigInteger big = BigInteger.valueOf(2).pow(100); BigDecimal dec = new BigDecimal("1.10").setScale(1, RoundingMode.HALF_UP);
        Shape s = new Circle(2); Point p = new Point(1, 2);
        char[] cs = "hello".toCharArray(); Character.isDigit(cs[0]); Integer.parseInt("42"); Long.parseLong("7"); Double.parseDouble("1.5");
        try { Object o = null; o.toString(); } catch (NullPointerException e) { sb.append(e.getClass().getSimpleName()); }
        System.out.printf("%s %d %.2f %s %s %s %d%n", joined, sum, s.area(), p, big, dec, sq.apply(add.apply(1, 2)) + grid.length + arr[0] + (first.isPresent() ? 1 : 0));
        System.out.println(String.format("%5d|%-5s|", 3, "x") + String.join("-", "a", "b") + Math.max(1, 2) + Math.abs(-3) + map + tree.firstKey() + dq.peek() + pq.peek()[0] + set.size());
    }
}
JAVA
  local envargs=()
  while IFS='=' read -r k v; do [ -n "$k" ] && envargs+=(--setenv "$k" "$v"); done < "$envfile"
  if echo "1 2 3" | bwrap --unshare-all --die-with-parent --ro-bind "$root" / --bind "$work" /code --tmpfs /tmp --proc /proc --dev /dev        --chdir /code --clearenv "${envargs[@]}" --setenv HOME /tmp        java $JAVA_FLAGS -XX:ArchiveClassesAtExit=/code/app.jsa Main.java >/dev/null 2>&1 && [ -s "$work/app.jsa" ]; then
    mkdir -p "$root/opt/cds" && cp "$work/app.jsa" "$root/opt/cds/app.jsa"
    echo "    Java class-data archive created"
  else
    echo "    Java class-data archive skipped (training run failed)"
  fi
  rm -rf "$work"
}

mkdir -p "$DEST"
for pair in "java:eclipse-temurin:17" "python:python:3.11-slim" "gcc:gcc:latest" "node:node:18-alpine"; do
  key=${pair%%:*}
  image=$(image_for "$key" "${pair#*:}")
  echo "==> $key <- $image"
  docker image inspect "$image" >/dev/null 2>&1 || docker pull -q "$image"

  tmp="$DEST/.$key.tmp"
  rm -rf "$tmp" && mkdir -p "$tmp"
  cid=$(docker create "$image")
  docker export "$cid" | tar -x -C "$tmp" --exclude='dev/*' 2>/dev/null || true
  docker rm "$cid" >/dev/null
  mkdir -p "$tmp/code" "$tmp/tmp" "$tmp/proc" "$tmp/dev"
  docker image inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$image" | sed '/^$/d' > "$DEST/$key.env"

  if [ "$key" = "java" ] && command -v bwrap >/dev/null; then
    train_java_cds "$tmp" "$DEST/$key.env"
  fi

  rm -rf "$DEST/$key"
  mv "$tmp" "$DEST/$key"
done
chmod -R a+rX "$DEST"
echo "Rootfs ready in $DEST"
