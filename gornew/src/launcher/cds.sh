
# Class data sharing: the classes a query loads at start come from an archive, made once for
# each install and Java, so a query starts sooner. The first run trains the archive in the
# background (StartupTraining) and runs its own query without it; later runs use it.
# GORNEW_CDS=off turns this off; GORNEW_CDS_DIR says where archives are kept (default
# ~/.cache/gornew), and can point at one trained ahead, as when building an image.
CDS_OPTS=""
if [ "$GORNEW_CDS" != "off" ] && [ "$cygwin" = "false" ] && [ "$msys" = "false" ] ; then
    CDS_DIR="${GORNEW_CDS_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/gornew}"
    if mkdir -p "$CDS_DIR" 2>/dev/null && [ -w "$CDS_DIR" ] ; then
        CDS_INSTALL=`printf %s "$APP_HOME" | cksum | cut -d' ' -f1`
        # A new jar or a new Java makes a new archive name, so a stale archive is never used.
        CDS_JAVA=`command -v "$JAVACMD" 2>/dev/null`
        CDS_BUILD=`ls -lL "$APP_HOME/lib" "$CDS_JAVA" 2>/dev/null | cksum | cut -d' ' -f1`
        CDS_ARCHIVE="$CDS_DIR/gornew-$CDS_INSTALL-$CDS_BUILD.jsa"
        # A training run that died leaves its lock; one older than half an hour is let go.
        find "$CDS_DIR" -maxdepth 1 -name 'gornew-*.lock' -mmin +30 -exec rmdir {} \; 2>/dev/null
        if [ -f "$CDS_ARCHIVE" ] ; then
            CDS_OPTS="\"-XX:SharedArchiveFile=$CDS_ARCHIVE\" -Xlog:cds=off -Xlog:cds+dynamic=off"
        elif [ ! -f "$CDS_ARCHIVE.failed" ] && mkdir "$CDS_ARCHIVE.lock" 2>/dev/null ; then
            (
                eval set -- $DEFAULT_JVM_OPTS $JAVA_OPTS $GOR_GORNEW_OPTS
                if nice "$JAVACMD" "$@" "-XX:ArchiveClassesAtExit=$CDS_ARCHIVE.tmp" -Xlog:cds=off \
                        -Xlog:cds+dynamic=off -classpath "$CLASSPATH" org.gorpipe.gornew.cli.StartupTraining \
                        && [ -s "$CDS_ARCHIVE.tmp" ] ; then
                    mv -f "$CDS_ARCHIVE.tmp" "$CDS_ARCHIVE"
                    for f in "$CDS_DIR/gornew-$CDS_INSTALL-"*.jsa ; do
                        [ "$f" = "$CDS_ARCHIVE" ] || rm -f "$f" "$f.failed"
                    done
                else
                    rm -f "$CDS_ARCHIVE.tmp"
                    touch "$CDS_ARCHIVE.failed"
                fi
                rmdir "$CDS_ARCHIVE.lock"
            ) </dev/null >/dev/null 2>&1 &
        fi
    fi
fi

