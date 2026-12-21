#!/bin/bash
# Checks that src/store.rt is the only file of the server that uses a function which changes files,
# so that everything it writes is held to the server's own folder.
cd "$(dirname "$0")/../src" || exit 1
writes='fs::(write|rename|remove_file|remove_dir|remove_dir_all|create_dir|create_dir_all|copy|hard_link|set_permissions|soft_link)\b'
writes+='|OpenOptions|DirBuilder|File::(create|create_new|options)|unix::fs::symlink|\bsymlink\(|set_len|set_permissions|set_times|set_modified'
writes+='|Command::new|linux::(open|creat|rename|unlink|mkdir|rmdir|link|symlink|truncate|chmod|chown|mknod|utime)'
if grep -nE "$writes" -- *.rt | grep -v '^store\.rt:'; then
    echo "only store.rt may write" >&2
    exit 1
fi
grep -qE 'fs::rename' store.rt && echo "only store.rt writes"
