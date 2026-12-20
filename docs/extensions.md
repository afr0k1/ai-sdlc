# Расширения DevFlow

В DevFlow есть точки подключения для внешнего исполнителя, MCP и скиллов.
Ни один адаптер не поставляется и не активируется по умолчанию. Настройка
провайдера моделей в `config/models.properties` от расширений не зависит.

Адаптер реализует соответствующий интерфейс из
[`DevFlowExtension`](../src/main/java/dev/devflow/extension/DevFlowExtension.java)
в отдельном доверенном JAR. Класс должен иметь публичный конструктор без аргументов
и сообщать версию через `version()`. Для компиляции адаптера соберите
`./gradlew extensionApiJar` и добавьте `build/libs/devflow-0.1.0-SNAPSHOT-extension-api.jar`
в его compile classpath. Не вкладывайте этот API JAR в адаптер: при запуске API уже есть в DevFlow.

| Контракт | Что получает DevFlow |
|---|---|
| `McpContext` | Справочный текст для анализа, backend или frontend. Подключение к выбранному MCP и права чтения настраиваются в будущем адаптере. DevFlow не передаёт модели список MCP-инструментов. |
| `SkillContext` | Текст инженерных инструкций для этапа. Чтение `SKILL.md` может делать адаптер; движок не запускает скрипты скилла и не назначает по нему разрешения. |
| `BackendAgent` / `FrontendAgent` | Выбор одного поддерживаемого варианта учебной правки. Адаптер получает подтверждённое ТЗ, исходник только своего учебного файла и справочный контекст; он не определяет SHA, допустимые правки, критерии тестов или решение о публикации. |

## Подключение после установки доверенного JAR

Создайте локальный `config/extensions.properties`. Включите только нужные
строки; ниже заполнители, соответствующих классов в поставке нет:

```properties
devflow.extensions.enabled=true
devflow.extensions.mcp-context=example.extensions.ReadOnlySources@1.0.0
devflow.extensions.skill-context=example.extensions.ReviewedSkills@1.0.0
devflow.extensions.backend-agent=example.extensions.BackendAdapter@1.0.0
devflow.extensions.frontend-agent=example.extensions.FrontendAdapter@1.0.0
```

Перезапустите сервер из корня проекта с этим JAR в локальном classpath:

```bash
java -Dloader.path=/absolute/path/to/trusted-extension.jar \
  -cp build/libs/devflow-0.1.0-SNAPSHOT.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher --spring.profiles.active=server
```

Для `scripts/run-verified-pilot.sh` задайте такой же абсолютный
`DEVFLOW_EXTENSION_JAR` в окружении. Если JAR не передан, скрипт запускает обычный `java -jar` без
дополнительных библиотек. Несовпадение версии, отсутствующий класс
или неправильный контракт при включённом расширении останавливают запуск,
а не переключают его на другой адаптер.

JAR выполняется внутри Java-процесса и должен быть доверенным кодом,
а не загруженным пользователем или моделью документом. Контракт ограничивает
то, что принимает DevFlow, но не изолирует Java-плагин. Используйте отдельные
учётные данные с минимальными правами. Параметры активации не доступны из API
задач или UI. Контекст ограничен по объёму, считается справочным и не получает
ID источников для критериев RAG. Версия сверяется с конфигурацией при загрузке,
пока без закрепления набора расширений в истории конкретной ревизии.
