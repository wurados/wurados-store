# Регистрация и настройка GitHub

Для аккаунта `wurados` уже настроены три публичных репозитория и секреты подписи для двух Android-проектов. Текущий каталог находится в [wurados/wurados-catalog](https://github.com/wurados/wurados-catalog). Шаги ниже описывают настройку новой копии инфраструктуры.

## 1. Аккаунт и авторизация

1. Откройте [регистрацию GitHub](https://github.com/signup). Создайте аккаунт, подтвердите адрес почты и включите двухфакторную аутентификацию.
2. В PowerShell из `C:\GPT\mobile tracker` авторизуйте установленный CLI. Браузер попросит подтвердить вход и, возможно, ввести код, показанный терминалом.

```powershell
$gh = (Resolve-Path '.\wurados-store\.local\bin\gh.exe').Path
& $gh auth login --hostname github.com --git-protocol https --web --scopes workflow
& $gh auth status
& $gh auth setup-git
$owner = (& $gh api user --jq '.login').Trim()
$accountId = (& $gh api user --jq '.id').Trim()
```

Область `workflow` нужна для первого push файлов GitHub Actions. На другом ПК можно установить CLI командой `winget install --id GitHub.cli --exact` и использовать `gh` из нового терминала. [Документация GitHub CLI](https://cli.github.com/manual/gh_auth_login)

## 2. Создание репозиториев

Три папки уже подготовлены рядом друг с другом. Убедитесь, что собираетесь разместить их код публично. APK в приватном репозитории потребует авторизации на устройстве, а текущая схема использует публичные Releases.

Выполните из рабочей папки после авторизации. Если репозиторий с таким именем уже существует, сначала проверьте его назначение.

```powershell
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
foreach ($repo in @('wurados-catalog', 'wurados-store', 'wurados-smoke')) {
    git -C $repo init -b main
    git -C $repo config user.name $owner
    git -C $repo config user.email "$accountId+$owner@users.noreply.github.com"
    git -C $repo add --all
    git -C $repo status --short
    git -C $repo commit -m 'Initial commit'
    & $gh repo create "$owner/$repo" --source $repo --public --remote origin --push
}
```

На вкладке Actions убедитесь, что проверка пустого каталога завершилась успешно. `wurados-store` хранит магазин, `wurados-catalog` хранит данные, `wurados-smoke` нужен для проверки публикации и обновления.

## 3. Секреты подписи и параметры

Для готовых APK ключи хранятся в `wurados-store/.local/keys`. Каждое приложение использует свой ключ. Сохраните резервную копию ключа и пароля вне публичного проекта. Для совместимого обновления готового локального APK используйте соответствующий локальный ключ при публикации. [Подпись Android-приложений](https://developer.android.com/studio/publish/app-signing)

```powershell
$keys = (Resolve-Path '.\wurados-store\.local\keys').Path
foreach ($spec in @(
    @{ Repo='wurados-store'; Key='store'; Name='WuradOS-Store' },
    @{ Repo='wurados-smoke'; Key='smoke'; Name='WuradOS-Smoke' }
)) {
    $repository = "$owner/$($spec.Repo)"
    [Convert]::ToBase64String([IO.File]::ReadAllBytes("$keys/$($spec.Key).p12")) |
        & $gh secret set ANDROID_KEYSTORE_B64 --repo $repository
    Get-Content -Raw -LiteralPath "$keys/$($spec.Key).key" |
        & $gh secret set ANDROID_STORE_PASSWORD --repo $repository
    Get-Content -Raw -LiteralPath "$keys/$($spec.Key).key" |
        & $gh secret set ANDROID_KEY_PASSWORD --repo $repository
    $spec.Repo | & $gh secret set ANDROID_KEY_ALIAS --repo $repository
    & $gh variable set APK_BASENAME --body $spec.Name --repo $repository
}
```

Base64 служит представлением двоичного ключа. За конфиденциальность отвечает хранилище GitHub Actions Secrets. Ключ, пароль и токены держите вне Git. Если хотите закрепить владельца каталога только в CI-сборках магазина, добавьте `gh variable set CATALOG_OWNER --body <ваш-логин> --repo <ваш-логин>/wurados-store`. [GitHub Actions Secrets](https://docs.github.com/en/actions/how-tos/write-workflows/choose-what-workflows-do/use-secrets)

## 4. Первый релиз

Для магазина и тестового приложения в исходниках уже заданы версия `1.0.0` и примечания к выпуску. Отправьте теги после настройки секретов.

```powershell
foreach ($repo in @('wurados-store', 'wurados-smoke')) {
    git -C $repo tag -a v1.0.0 -m 'Version 1.0.0'
    git -C $repo push origin v1.0.0
}
```

Откройте Actions, дождитесь результата и добавьте оба релиза в центральный каталог по [руководству публикации](PUBLISHING_GUIDE.md). На телефоне подключите аккаунт с опубликованным каталогом. Цепочка ежедневной работы проходит от удалённой сессии Windows и Codex через GitHub Actions и Releases к магазину на Android.
