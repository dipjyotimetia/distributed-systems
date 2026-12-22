.PHONY: build test run check docker operators

build:
	go build -o bin/simulation-client ./cmd/simulation-client

test:
	go vet ./...
	go test -race ./...

run:
	go run ./cmd/simulation-client run

check:
	go run ./cmd/simulation-client check

docker:
	docker build -t simulation-client:latest .

# Give two seeded customers the staff role in the local Compose database, and print their ids.
operators:
	docker compose -f ../docker-compose.yml exec -T postgres psql -v ON_ERROR_STOP=1 -U postgres -d banking_app -c \
	  "UPDATE user_service.users SET roles = 'ADMIN' WHERE username IN ('harper.clark.001', 'ava.thompson.002') RETURNING id, username"
