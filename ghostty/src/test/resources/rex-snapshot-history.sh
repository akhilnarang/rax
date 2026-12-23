#!/bin/sh
# Typed into a new shell pane of a Rex server; the snapshot is the one Rex sent at the start of the
# pane's stream afterwards. Its scrollback fills four history pages.
clear
i=1
while [ $i -le 2800 ]; do
  printf 'history %04d \033[3%dmcolour\033[0m\n' $i $((i % 8))
  i=$((i + 1))
done
printf 'END OF HISTORY\n'
