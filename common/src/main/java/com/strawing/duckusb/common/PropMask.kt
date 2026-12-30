package com.strawing.duckusb.common

object PropMask {

    private fun sh(script: String) = script.trimIndent().replace('¤', '$')

    val FUNCS: String = sh("""
        noadb() { echo "¤1" | awk -F, '{o="";for(i=1;i<=NF;i++)if(¤i!="adb"&&¤i!="")o=(o==""?¤i:o","¤i);print(o==""?"mtp":o)}'; }
        jdwp_live() { grep -qE ' 00010000 0005 [0-9A-Fa-f]+ [0-9]+ @jdwp-control¤' /proc/net/unix 2>/dev/null; }
        true_persist() {
            TP=¤("¤RP" -P persist.sys.usb.config 2>/dev/null)
            case "¤TP" in ''|*[!a-z0-9,_]*) TP=¤(getprop sys.usb.config) ;; esac
            [ -z "¤TP" ] && TP=mtp
            echo "¤TP"
        }
        mask_pairs() {
            CFG=¤(getprop sys.usb.config)
            echo "persist.sys.usb.config=¤(noadb "¤(true_persist)")"
            [ "¤(getprop sys.usb.state)" = "¤CFG" ] && echo "sys.usb.state=¤(noadb "¤CFG")"
            if jdwp_live; then
                [ "¤(getprop init.svc.adbd)" = stopped ] && pidof adbd >/dev/null 2>&1 && echo "init.svc.adbd=running"
            else
                echo "init.svc.adbd=stopped"
            fi
        }
        apply_mask() {
            rc=0
            for pair in ¤(mask_pairs); do
                key=¤{pair%%=*}
                want=¤{pair#*=}
                [ "¤(getprop ¤key)" = "¤want" ] || "¤RP" -n "¤key" "¤want" || rc=1
            done
            return ¤rc
        }
        restore_mask() {
            rc=0
            T=¤(true_persist)
            C=¤(getprop persist.sys.usb.config)
            [ "¤C" != "¤T" ] && case "¤C" in "¤(noadb "¤T")"|mtp) "¤RP" -n persist.sys.usb.config "¤T" || rc=1 ;; esac
            T=¤(getprop sys.usb.config)
            [ -z "¤T" ] && T=mtp
            C=¤(getprop sys.usb.state)
            [ "¤C" != "¤T" ] && case "¤C" in "¤(noadb "¤T")"|mtp) "¤RP" -n sys.usb.state "¤T" || rc=1 ;; esac
            [ "¤(getprop init.svc.adbd)" = stopped ] && pidof adbd >/dev/null 2>&1 && { "¤RP" -n init.svc.adbd running || rc=1; }
            return ¤rc
        }
    """)

    val REAL_STATE: String = sh("""
        S=¤(getprop sys.usb.state)
        C=¤(getprop sys.usb.config)
        if [ "¤S" != "¤C" ] && [ "¤S" = "¤(noadb "¤C")" ]; then echo "sys.usb.state=¤C*"; else echo "sys.usb.state=¤S"; fi
    """)

    val FIND_RESETPROP: String = sh("""
        RP=
        for candidate in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop; do
            [ -x "¤candidate" ] && RP="¤candidate" && break
        done
        [ -z "¤RP" ] && RP=¤(command -v resetprop 2>/dev/null)
    """)

    val RESTORE_SCRIPT: String = "(\n$FIND_RESETPROP\n[ -z \"\$RP\" ] && exit 1\n$FUNCS\nrestore_mask\nexit \$?\n)"

    val APPLY_SCRIPT: String = "(\n$FIND_RESETPROP\n[ -z \"\$RP\" ] && exit 1\n$FUNCS\napply_mask\nexit \$?\n)"
}
