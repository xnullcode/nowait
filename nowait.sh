#!/bin/bash

# ──────────────────────────────────────────────────────────────
# Nowait Cafe — Kubernetes Management Console
# Portable macOS/Linux terminal menu for managing the K8s stack.
# Usage:  ./nowait.sh
# ──────────────────────────────────────────────────────────────

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR" || exit 1

SERVICES=(auth-service menu-service order-service payment-service gateway-service frontend)

# ─── Colors ──────────────────────────────────────────────────
BOLD='\033[1m'
DIM='\033[2m'
CYAN='\033[36m'
GREEN='\033[32m'
YELLOW='\033[33m'
RED='\033[31m'
RESET='\033[0m'

# ─── Privilege Detection (no unconditional sudo) ──────────────
SUDO_BIN=""
if ! docker info &>/dev/null 2>&1 || ! kubectl version --client &>/dev/null 2>&1; then
    if command -v sudo &>/dev/null && sudo docker info &>/dev/null 2>&1; then
        SUDO_BIN="sudo"
    fi
fi

run_minikube() {
    if minikube status &>/dev/null; then
        minikube "$@"
    elif [[ -n "$SUDO_BIN" ]]; then
        "$SUDO_BIN" minikube "$@"
    else
        minikube "$@"
    fi
}

run_kubectl() {
    if kubectl config current-context &>/dev/null; then
        kubectl "$@"
    elif [[ -n "$SUDO_BIN" ]]; then
        "$SUDO_BIN" kubectl "$@"
    else
        kubectl "$@"
    fi
}

run_docker() {
    if docker info &>/dev/null; then
        docker "$@"
    elif [[ -n "$SUDO_BIN" ]]; then
        "$SUDO_BIN" docker "$@"
    else
        docker "$@"
    fi
}

# ─── Helpers ─────────────────────────────────────────────────
banner() {
    clear
    echo -e "${BOLD}${CYAN}"
    echo "  ┌─────────────────────────────────────────┐"
    echo "  │             NOWAIT CONSOLE              │"
    echo "  └─────────────────────────────────────────┘"
    echo -e "${RESET}"
}

info()    { echo -e "  ${CYAN}ℹ${RESET}  $1"; }
success() { echo -e "  ${GREEN}✓${RESET}  $1"; }
warn()    { echo -e "  ${YELLOW}⚠${RESET}  $1"; }
fail()    { echo -e "  ${RED}✗${RESET}  $1"; }
divider() { echo -e "  ${DIM}─────────────────────────────────────────${RESET}"; }

press_enter() {
    echo ""
    read -rp "  Press Enter to return to menu..." _
}

extract_ngrok_url() {
    curl -s http://127.0.0.1:4040/api/tunnels 2>/dev/null \
        | sed -n 's/.*"public_url":"\(https:\/\/[^"]*\)".*/\1/p' \
        | head -n 1
}

is_minikube_running() {
    run_minikube status --format='{{.Host}}' 2>/dev/null | grep -q "Running"
}

is_port_forward_running() {
    pgrep -f "kubectl port-forward svc/frontend 3000:80" &>/dev/null
}

is_ngrok_running() {
    pgrep -f "ngrok http 3000" &>/dev/null
}

load_env_file() {
    if [[ -f ".env" ]]; then
        set -a
        # shellcheck disable=SC1091
        source ".env"
        set +a
    fi
}

ensure_secrets() {
    if run_kubectl get secret nowait-secrets &>/dev/null; then
        success "Kubernetes secret 'nowait-secrets' already exists"
        return 0
    fi

    if ! command -v openssl &>/dev/null; then
        fail "openssl is required to generate a local 2048-bit RSA JWT keypair."
        return 1
    fi

    load_env_file
    local db_user="${DB_USER:-nowait_user}"
    local db_pass="${DB_PASSWORD:-${DB_PASS:-nowait_password}}"
    local rzp_id="${RAZORPAY_KEY_ID:-rzp_dev_placeholder}"
    local rzp_secret="${RAZORPAY_KEY_SECRET:-rzp_dev_placeholder_secret}"
    local internal_secret="${INTERNAL_PAYMENT_SECRET:-$(openssl rand -hex 24)}"

    local tmpdir
    tmpdir="$(mktemp -d)"
    trap 'rm -rf "$tmpdir"' RETURN

    info "Generating local 2048-bit RSA JWT keypair..."
    openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$tmpdir/jwt_private.pem" &>/dev/null || return 1
    openssl rsa -pubout -in "$tmpdir/jwt_private.pem" -out "$tmpdir/jwt_public.pem" &>/dev/null || return 1

    info "Creating Kubernetes secret 'nowait-secrets'..."
    run_kubectl create secret generic nowait-secrets \
        --from-literal=DB_USER="$db_user" \
        --from-literal=DB_PASS="$db_pass" \
        --from-literal=DB_PASSWORD="$db_pass" \
        --from-file=JWT_PRIVATE_KEY="$tmpdir/jwt_private.pem" \
        --from-file=JWT_PUBLIC_KEY="$tmpdir/jwt_public.pem" \
        --from-literal=RAZORPAY_KEY_ID="$rzp_id" \
        --from-literal=RAZORPAY_KEY_SECRET="$rzp_secret" \
        --from-literal=INTERNAL_PAYMENT_SECRET="$internal_secret" || return 1

    success "Created 'nowait-secrets' (set real RAZORPAY_KEY_ID/RAZORPAY_KEY_SECRET in .env for live payments)"
}

ensure_images() {
    info "Checking Docker images inside Minikube..."
    # shellcheck disable=SC2046
    eval "$(run_minikube docker-env)"

    for svc in "${SERVICES[@]}"; do
        local image="nowait/${svc}:latest"
        if run_docker image inspect "$image" &>/dev/null; then
            success "Image present: $image"
        else
            info "Building missing image: $image..."
            run_docker build -t "$image" "./${svc}" || {
                fail "Failed to build $image"
                return 1
            }
            success "Built $image"
        fi
    done
}

apply_manifests() {
    info "Applying Kubernetes manifests..."
    run_kubectl apply -f k8s/base/configmaps.yaml
    run_kubectl apply -f k8s/base/postgres.yaml
    run_kubectl apply -f k8s/auth/
    run_kubectl apply -f k8s/menu/
    run_kubectl apply -f k8s/order/
    run_kubectl apply -f k8s/payment/
    run_kubectl apply -f k8s/gateway/
    run_kubectl apply -f k8s/frontend/
    success "Manifests applied"
}

bootstrap_cluster() {
    ensure_secrets || return 1
    echo ""
    ensure_images || return 1
    echo ""
    apply_manifests || return 1
}

# ─── 1. Status ───────────────────────────────────────────────
show_status() {
    banner
    echo -e "  ${BOLD}System Status${RESET}"
    divider
    echo ""

    if is_minikube_running; then
        success "Minikube         ${GREEN}Running${RESET}"
    else
        fail "Minikube         ${RED}Stopped${RESET}"
        echo ""
        warn "Cluster is not running. Start it first."
        press_enter
        return
    fi

    if is_port_forward_running; then
        success "Port-forward     ${GREEN}Active${RESET}  →  http://localhost:3000"
    else
        fail "Port-forward     ${RED}Inactive${RESET}"
    fi

    if is_ngrok_running; then
        NGROK_URL="$(extract_ngrok_url)"
        if [[ -n "$NGROK_URL" ]]; then
            success "Ngrok            ${GREEN}Active${RESET}  →  $NGROK_URL"
        else
            success "Ngrok            ${GREEN}Active${RESET}  →  check http://127.0.0.1:4040"
        fi
    else
        echo -e "  ${DIM}○${RESET}  Ngrok            ${DIM}Not running${RESET}"
    fi

    echo ""
    divider
    echo -e "  ${BOLD}Pod Status${RESET}"
    divider
    echo ""
    run_kubectl get pods --no-headers 2>/dev/null | while IFS= read -r line; do
        POD_NAME="$(echo "$line" | awk '{print $1}')"
        STATUS="$(echo "$line" | awk '{print $3}')"
        READY="$(echo "$line" | awk '{print $2}')"
        if [[ "$STATUS" == "Running" ]]; then
            echo -e "  ${GREEN}●${RESET}  ${POD_NAME}  ${DIM}(${READY} ready)${RESET}"
        else
            echo -e "  ${RED}●${RESET}  ${POD_NAME}  ${YELLOW}${STATUS}${RESET}"
        fi
    done

    press_enter
}

# ─── 2. Start ────────────────────────────────────────────────
start_menu() {
    banner
    echo -e "  ${BOLD}Start Services${RESET}"
    divider
    echo ""
    echo -e "  ${CYAN}1${RESET})  Start Local (port-forward)  ${DIM}(http://localhost:3000)${RESET}"
    echo -e "  ${CYAN}2${RESET})  Start Local (NodePort URL)  ${DIM}(dynamic minikube service URL)${RESET}"
    echo -e "  ${CYAN}3${RESET})  Start Public                ${DIM}(localhost:3000 + ngrok tunnel)${RESET}"
    echo -e "  ${CYAN}4${RESET})  Start Ngrok Only            ${DIM}(cluster already running)${RESET}"
    echo -e "  ${CYAN}0${RESET})  Back"
    echo ""
    read -rp "  Select: " choice

    case $choice in
        1) do_start false "port-forward" ;;
        2) do_start false "nodeport" ;;
        3) do_start true "port-forward" ;;
        4) do_ngrok_only ;;
        0|"") return ;;
        *) warn "Invalid option." && sleep 1 ;;
    esac
}

do_start() {
    local with_ngrok=$1
    local access_mode="${2:-port-forward}"
    banner
    echo -e "  ${BOLD}Starting Nowait Cafe...${RESET}"
    divider
    echo ""

    if is_minikube_running; then
        success "Minikube already running"
    else
        info "Starting Minikube..."
        run_minikube start
        echo ""
        success "Minikube started"
    fi

    echo ""
    if ! bootstrap_cluster; then
        fail "Bootstrap failed. See errors above."
        press_enter
        return
    fi

    echo ""
    info "Waiting for pods to become ready..."
    if run_kubectl wait --for=condition=Ready pods --all --timeout=180s 2>/dev/null; then
        success "All pods are healthy"
    else
        warn "Some pods may not be ready yet. Check status."
    fi

    echo ""
    if [[ "$access_mode" == "nodeport" ]]; then
        local nodeport_url
        nodeport_url="$(run_minikube service frontend --url 2>/dev/null | head -n 1)"
        if [[ -n "$nodeport_url" ]]; then
            success "Frontend NodePort URL: ${BOLD}${nodeport_url}${RESET}"
        else
            warn "Could not resolve NodePort URL. Falling back to port-forward."
            access_mode="port-forward"
        fi
    fi

    if [[ "$access_mode" == "port-forward" ]]; then
        if is_port_forward_running; then
            success "Port-forward already active"
        else
            info "Starting port-forward..."
            run_kubectl port-forward svc/frontend 3000:80 &>/dev/null &
            sleep 2
            if is_port_forward_running; then
                success "Frontend live at ${BOLD}http://localhost:3000${RESET}"
            else
                fail "Port-forward failed. Try again from the menu."
            fi
        fi
    fi

    if $with_ngrok; then
        echo ""
        do_ngrok_only_inner
    fi

    press_enter
}

do_ngrok_only() {
    banner
    echo -e "  ${BOLD}Starting Ngrok Tunnel${RESET}"
    divider
    echo ""

    if ! is_minikube_running; then
        fail "Minikube is not running. Start the cluster first."
        press_enter
        return
    fi

    if ! is_port_forward_running; then
        warn "Port-forward is not active. Starting it first..."
        run_kubectl port-forward svc/frontend 3000:80 &>/dev/null &
        sleep 2
    fi

    do_ngrok_only_inner
    press_enter
}

do_ngrok_only_inner() {
    if ! command -v ngrok &>/dev/null; then
        fail "Ngrok is not installed."
        return
    fi

    if is_ngrok_running; then
        success "Ngrok is already running"
        NGROK_URL="$(extract_ngrok_url)"
        [[ -n "$NGROK_URL" ]] && success "Public URL: ${BOLD}$NGROK_URL${RESET}"
        return
    fi

    info "Starting ngrok..."
    ngrok http 3000 --log=stdout &>/dev/null &
    sleep 4

    NGROK_URL="$(extract_ngrok_url)"
    if [[ -n "$NGROK_URL" ]]; then
        success "Public URL: ${BOLD}$NGROK_URL${RESET}"
        read -rp "  Using cross-origin calls to gateway directly? Add $NGROK_URL to CORS_ALLOWED_ORIGINS? [y/N]: " cors_choice
        if [[ "$cors_choice" == "y" || "$cors_choice" == "Y" ]]; then
            local current_origins
            current_origins="$(run_kubectl get configmap nowait-config -o jsonpath='{.data.CORS_ALLOWED_ORIGINS}' 2>/dev/null)"
            if [[ -n "$current_origins" && "$current_origins" != *"$NGROK_URL"* ]]; then
                local updated_origins="${current_origins},${NGROK_URL}"
                run_kubectl patch configmap nowait-config --type merge \
                    -p "{\"data\":{\"CORS_ALLOWED_ORIGINS\":\"${updated_origins}\"}}" >/dev/null
                run_kubectl rollout restart deployment gateway-service >/dev/null
                success "Updated CORS_ALLOWED_ORIGINS and restarted gateway-service"
            fi
        fi
    else
        warn "Ngrok started but URL not available. Check http://127.0.0.1:4040"
    fi
}

# ─── 3. Stop ─────────────────────────────────────────────────
stop_menu() {
    banner
    echo -e "  ${BOLD}Stop Services${RESET}"
    divider
    echo ""
    echo -e "  ${CYAN}1${RESET})  Stop All           ${DIM}(ngrok + port-forward + minikube)${RESET}"
    echo -e "  ${CYAN}2${RESET})  Stop Ngrok Only    ${DIM}(keep cluster running locally)${RESET}"
    echo -e "  ${CYAN}3${RESET})  Stop Port-forward  ${DIM}(disconnect localhost:3000)${RESET}"
    echo -e "  ${CYAN}0${RESET})  Back"
    echo ""
    read -rp "  Select: " choice

    case $choice in
        1) do_stop_all ;;
        2) do_stop_ngrok ;;
        3) do_stop_portforward ;;
        0|"") return ;;
        *) warn "Invalid option." && sleep 1 ;;
    esac
}

do_stop_all() {
    banner
    echo -e "  ${BOLD}Stopping Everything...${RESET}"
    divider
    echo ""

    do_stop_ngrok_inner
    do_stop_portforward_inner

    info "Stopping Minikube (data will be preserved)..."
    run_minikube stop
    success "Minikube stopped"

    press_enter
}

do_stop_ngrok() {
    banner
    do_stop_ngrok_inner
    press_enter
}

do_stop_ngrok_inner() {
    if is_ngrok_running; then
        pkill -f "ngrok http 3000" 2>/dev/null
        success "Ngrok stopped"
    else
        echo -e "  ${DIM}○${RESET}  Ngrok was not running"
    fi
}

do_stop_portforward() {
    banner
    do_stop_portforward_inner
    press_enter
}

do_stop_portforward_inner() {
    if is_port_forward_running; then
        pkill -f "kubectl port-forward svc/frontend 3000:80" 2>/dev/null
        success "Port-forward stopped"
    else
        echo -e "  ${DIM}○${RESET}  Port-forward was not running"
    fi
}

# ─── 4. Logs ─────────────────────────────────────────────────
logs_menu() {
    banner
    echo -e "  ${BOLD}View Logs${RESET}"
    divider
    echo ""

    if ! is_minikube_running; then
        fail "Minikube is not running."
        press_enter
        return
    fi

    PODS=()
    while IFS= read -r pod_name; do
        [[ -n "$pod_name" ]] && PODS+=("$pod_name")
    done < <(run_kubectl get pods --no-headers -o custom-columns=":metadata.name" 2>/dev/null)

    if [[ ${#PODS[@]} -eq 0 ]]; then
        fail "No pods found."
        press_enter
        return
    fi

    for i in "${!PODS[@]}"; do
        echo -e "  ${CYAN}$((i+1))${RESET})  ${PODS[$i]}"
    done
    echo -e "  ${CYAN}0${RESET})  Back"
    echo ""
    read -rp "  Select pod: " choice

    if [[ "$choice" == "0" || -z "$choice" ]]; then
        return
    fi

    idx=$((choice - 1))
    if [[ $idx -ge 0 && $idx -lt ${#PODS[@]} ]]; then
        local pod="${PODS[$idx]}"
        banner
        echo -e "  ${BOLD}Logs: ${CYAN}${pod}${RESET}"
        echo -e "  ${DIM}(showing last 80 lines, press Ctrl+C to stop live tail)${RESET}"
        divider
        echo ""
        run_kubectl logs "$pod" --tail=80 -f 2>/dev/null
        press_enter
    else
        warn "Invalid selection."
        sleep 1
    fi
}

# ─── 5. Rebuild Frontend ────────────────────────────────────
rebuild_frontend() {
    banner
    echo -e "  ${BOLD}Rebuild Frontend${RESET}"
    divider
    echo ""

    if ! is_minikube_running; then
        fail "Minikube is not running. Start it first."
        press_enter
        return
    fi

    info "Building frontend Docker image inside Minikube..."
    echo ""

    # shellcheck disable=SC2046
    eval "$(run_minikube docker-env)"
    run_docker build -t nowait/frontend:latest ./frontend

    echo ""
    info "Restarting frontend deployment..."
    run_kubectl rollout restart deployment frontend
    sleep 2

    success "Frontend rebuilt and redeployed!"
    echo ""
    warn "Port-forward may drop briefly. It will reconnect automatically."

    if ! is_port_forward_running; then
        sleep 5
        run_kubectl port-forward svc/frontend 3000:80 &>/dev/null &
        sleep 2
        is_port_forward_running && success "Port-forward reconnected"
    fi

    press_enter
}

# ─── Main Menu ───────────────────────────────────────────────
main_menu() {
    while true; do
        banner

        if is_minikube_running; then
            echo -e "  Cluster: ${GREEN}●${RESET} Running    Local: $(is_port_forward_running && echo -e "${GREEN}●${RESET} Active" || echo -e "${RED}●${RESET} Inactive")    Ngrok: $(is_ngrok_running && echo -e "${GREEN}●${RESET} Active" || echo -e "${DIM}○ Off${RESET}")"
        else
            echo -e "  Cluster: ${RED}●${RESET} Stopped"
        fi

        echo ""
        divider
        echo ""
        echo -e "  ${CYAN}1${RESET})  ${BOLD}Start${RESET}             Launch the cluster & services"
        echo -e "  ${CYAN}2${RESET})  ${BOLD}Stop${RESET}              Shut down services"
        echo -e "  ${CYAN}3${RESET})  ${BOLD}Status${RESET}            View cluster & pod health"
        echo -e "  ${CYAN}4${RESET})  ${BOLD}Logs${RESET}              Tail logs from a pod"
        echo -e "  ${CYAN}5${RESET})  ${BOLD}Rebuild Frontend${RESET}  Rebuild & redeploy the frontend"
        echo ""
        echo -e "  ${CYAN}0${RESET})  ${DIM}Exit${RESET}"
        echo ""
        read -rp "  Select: " choice

        case $choice in
            1) start_menu ;;
            2) stop_menu ;;
            3) show_status ;;
            4) logs_menu ;;
            5) rebuild_frontend ;;
            0) echo "" && echo -e "  ${DIM}Goodbye! ☕${RESET}" && echo "" && exit 0 ;;
            *) warn "Invalid option." && sleep 1 ;;
        esac
    done
}

# ─── Entry Point ─────────────────────────────────────────────
main_menu
