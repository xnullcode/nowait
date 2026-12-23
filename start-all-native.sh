#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

if [[ -f ".env" ]]; then
    set -a
    # shellcheck disable=SC1091
    source ".env"
    set +a
fi

REQUIRED_VARS=(
    JWT_PRIVATE_KEY
    JWT_PUBLIC_KEY
    RAZORPAY_KEY_ID
    RAZORPAY_KEY_SECRET
    INTERNAL_PAYMENT_SECRET
)

MISSING_VARS=()
for var in "${REQUIRED_VARS[@]}"; do
    if [[ -z "${!var:-}" ]]; then
        MISSING_VARS+=("$var")
    fi
done

if [[ ${#MISSING_VARS[@]} -gt 0 ]]; then
    echo "ERROR: Missing required environment variable(s): ${MISSING_VARS[*]}" >&2
    echo "Copy .env.example to .env and populate all required values before running this script." >&2
    exit 1
fi

export DB_USER="${DB_USER:-nowait_user}"
export DB_PASSWORD="${DB_PASSWORD:-nowait_password}"
export CORS_ALLOWED_ORIGINS="${CORS_ALLOWED_ORIGINS:-http://localhost:3000,http://localhost:5173}"
export JPA_SHOW_SQL="${JPA_SHOW_SQL:-false}"

# Gateway
nohup java -jar gateway-service/target/gateway-service-0.0.1-SNAPSHOT.jar > gateway.log 2>&1 &

# Auth
DATABASE_URL=jdbc:postgresql://localhost:5432/auth_db \
MENU_SERVICE_URL=http://localhost:8082 \
nohup java -jar auth-service/target/auth-service-0.0.1-SNAPSHOT.jar > auth.log 2>&1 &

# Menu
DATABASE_URL=jdbc:postgresql://localhost:5433/menu_db \
nohup java -jar menu-service/target/menu-service-0.0.1-SNAPSHOT.jar > menu.log 2>&1 &

# Order
DATABASE_URL=jdbc:postgresql://localhost:5434/order_db \
MENU_SERVICE_URL=http://localhost:8082 \
nohup java -jar order-service/target/order-service-0.0.1-SNAPSHOT.jar > order.log 2>&1 &

# Payment
DATABASE_URL=jdbc:postgresql://localhost:5435/payment_db \
MENU_SERVICE_URL=http://localhost:8082 \
ORDER_SERVICE_URL=http://localhost:8083 \
nohup java -jar payment-service/target/payment-service-0.0.1-SNAPSHOT.jar > payment.log 2>&1 &

echo "All services started."
