Write-Host "Остановка инфраструктуры..." -ForegroundColor Yellow

$envFile = if (Test-Path ".secrets/dev/.env")
{
    ".secrets/dev/.env"
}
else
{
    ".secrets/dev/.env.example"
}

docker compose --env-file $envFile down