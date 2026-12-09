$ErrorActionPreference = "Stop"

if (-not (Test-Path ".secrets/dev/.env"))
{
    Write-Host "Создание .secrets/dev/.env из шаблона .env.example..." -ForegroundColor Yellow
    Copy-Item ".secrets/dev/.env.example" ".secrets/dev/.env"
}

Write-Host "Сборка JAR-файлов сервисов через Gradle..." -ForegroundColor Cyan
./gradlew.bat bootJar -x test

Write-Host "Запуск локальной инфраструктуры и микросервисов..." -ForegroundColor Cyan
docker compose --env-file .secrets/dev/.env up -d --build --wait
docker compose --env-file .secrets/dev/.env ps