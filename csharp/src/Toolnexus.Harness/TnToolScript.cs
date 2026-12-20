namespace Toolnexus.Harness;

/// <summary>The byte-exact <c>tn-tool</c> sh script written into the bridge directory (shared with every port;
/// <c>conformance/freehand/tn_tool.json</c> pins it).</summary>
internal static class TnToolScript
{
    internal const string Text = """
#!/bin/sh
# tn-tool: call a host tool from the shell. Written by toolnexus freehand; do not edit.
LC_ALL=C
export LC_ALL
usage() {
	printf '%s\n' 'tn-tool: usage: tn-tool list [PREFIX] | help NAME | call NAME [JSON]' >&2
	exit 2
}
dir=${TOOLNEXUS_BRIDGE:-}
if [ -z "$dir" ] || [ ! -p "$dir/req" ]; then
	printf '%s\n' 'tn-tool: no tool bridge in this shell' >&2
	exit 2
fi
parent=${TOOLNEXUS_CALL_ID:-}
case $parent in *[\"\\]*) parent= ;; esac
run=${TOOLNEXUS_RUN:-}
case $run in *[!0-9a-f]*) run= ;; esac
op=${1:-}
name=
case $op in
list) [ $# -le 2 ] || usage; name=${2:-} ;;
help) [ $# -eq 2 ] || usage; name=$2 ;;
call) { [ $# -eq 2 ] || [ $# -eq 3 ]; } || usage; name=$2 ;;
*) usage ;;
esac
if [ "$op" != list ] || [ -n "$name" ]; then
	case $name in
	'' | *[!A-Za-z0-9_.:-]*)
		printf 'tn-tool: unknown tool %s\n' "$name" >&2
		exit 2
		;;
	esac
fi
req='{"op":"'$op'","parent":"'$parent'","run":"'$run'"'
req=$req',"name":"'$name'"'
if [ "$op" = call ]; then
	args=${3:-}
	[ -n "$args" ] || args='{}'
	req=$req',"args":'$args
fi
req=$req'}'
r=$dir/r.$$.1
q=
trap 'rm -f "$r" ${q:+"$q"}' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
rm -f "$r"
mkfifo -m 600 "$r" || exit 2
b=$(printf '%s' "$req" | base64) || exit 2
nl='
'
oifs=$IFS
IFS=$nl
set -f
set -- $b
IFS=
b="$*"
IFS=$oifs
set +f
line="$r	$b"
# lengths are bytes (LC_ALL=C); a line of at most 512 bytes, newline included,
# is one atomic write on every PIPE_BUF (macOS 512, Linux 4096)
if [ ${#line} -gt 511 ]; then
	q=$dir/q.$$.1
	(umask 077 && printf '%s' "$req" >"$q") || exit 2
	line="$r	@$q"
fi
printf '%s\n' "$line" >"$dir/req" || exit 2
exec 3<"$r"
st=
IFS= read -r st <&3
case $st in
ok) cat <&3; code=0 ;;
err) cat <&3; code=1 ;;
'exit '*) cat <&3 >&2; code=${st#exit } ;;
*) printf '%s\n' 'tn-tool: no reply from the host' >&2; code=2 ;;
esac
exec 3<&-
exit "$code"
""" + "\n";
}
