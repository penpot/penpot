#!/usr/bin/env bash

SCRIPT_DIR=$(dirname $0);
source $SCRIPT_DIR/../../backend/scripts/_env;

if [ -f $SCRIPT_DIR/../../backend/scripts/_env.local ]; then
    source $SCRIPT_DIR/../../backend/scripts/_env.local;
fi

export PENPOT_INTERNAL_URI=https://localhost:3449/

bb -i '(babashka.wait/wait-for-port "localhost" 9630)';
bb -i '(babashka.wait/wait-for-path "target/app.js")';
sleep 2;

exec node target/app.js
