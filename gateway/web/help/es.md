# Ayuda de HachiNeo

HachiNeo ejecuta **Antigravity CLI (agy)** en tu teléfono, le añade una interfaz gráfica e incluye un conjunto completo de herramientas de desarrollo. Puede leer y escribir archivos, ejecutar comandos e iniciar servidores locales, igual que en un terminal de un ordenador.

## Primeros pasos

1. **Instala el kit de herramientas**: la primera vez que abras la app, marca los módulos que quieras instalar. La selección predeterminada ocupa unos 330 MB. Si la instalación se interrumpe, se reanuda donde se quedó.
2. **Inicia sesión o añade una clave**: autoriza tu cuenta de Antigravity una vez en el navegador o introduce una clave de API de Gemini o un endpoint personalizado compatible con Gemini.
3. **Inicia una conversación**: toca ＋ en la barra superior o Nuevo chat en la barra lateral.
4. **Pon el asistente a trabajar**: te pedirá permiso antes de editar archivos o ejecutar comandos. Puedes cambiar el modo de permisos debajo del cuadro de texto.

## La pantalla

En el extremo derecho de la barra superior normalmente solo aparece ⋯. Tócalo para desplegar a su izquierda los accesos directos que más usas. Tócalo de nuevo (ahora es ›) para ocultarlos. La app recuerda cómo los dejaste.

| Botón | Qué hace |
|---|---|
| 📁 | Archivos: explora, edita y previsualiza archivos del espacio de trabajo |
| >_ | Terminal: el mismo kit de herramientas que usa el asistente |
| 🌐 | Navegador: abre servidores locales y enlaces de las respuestas; en una tableta se acopla a la derecha |
| ‹› | Paleta de comandos: comandos de barra, habilidades y acciones habituales |
| ＋ | Nueva conversación |
| ⋯ | Muestra u oculta los botones anteriores |

El botón de menú de la esquina superior izquierda abre la barra lateral. Arriba están los destinos principales (Chats, Proyectos y Tareas programadas; Extensiones, Capacidades, Uso y Ayuda están en Más). En el centro aparecen los chats recientes y, abajo, la fila de la cuenta, que abre Ajustes.

La línea fina de progreso situada en el borde inferior de la barra superior indica el **uso del contexto**: cuanto más se extiende hacia la derecha, más lleno está. La segunda mitad del subtítulo de la barra superior resume el contexto y el consumo del proveedor actual: el porcentaje de cuota utilizado si has iniciado sesión con una suscripción o el total de tokens de hoy si usas una clave de API. Si un endpoint no informa del tamaño de su ventana de contexto, rellena **Ventana de contexto** en Endpoint personalizado compatible con Gemini, dentro de **Proveedor y modelo** en Ajustes. La línea de compactación y la escala se ajustarán a ese valor; si lo dejas vacío, el resumen mostrará «capacidad desconocida». Toca el resumen de contexto y cuota del subtítulo (o la línea fina) para ver los detalles. En **Cuota y gasto**, al principio de la página Uso, puedes consultar las cuotas y el consumo de tokens de todos los proveedores, además de los avisos de cuota baja. En la zona de escritura, ＋ permite adjuntar archivos y acceder a acciones habituales. La fila inferior muestra el modelo, el nivel de razonamiento y el modo de permisos; toca cualquiera de ellos para cambiarlo. El selector de modelos solo muestra los proveedores que puedes usar: no incluye las cuentas de suscripción en las que no has iniciado sesión. Para ocultar un proveedor que ya has configurado, selecciónalo en **Proveedor y modelo** en Ajustes y desactiva **Mostrar en el selector de modelos**. Se conserva su configuración y el proveedor en uso siempre aparece en la lista.

## Personaliza la app

- **Apariencia**: Ajustes → General → Apariencia ofrece cuatro estilos: Nativo, Qiusuo, Zhuyue y Material, todos con modo claro y oscuro. Material toma los colores del fondo de pantalla (Material You).
- **Color de acento**: en Ajustes → General → Color de acento puedes elegir entre ocho colores predefinidos o usar uno propio. El color se ajusta a la apariencia activa para que se vea bien tanto en modo claro como oscuro.
- **Botones debajo de los mensajes**: en Ajustes → General, toca los que no uses (por ejemplo, Marcar o Reenviar) para ocultarlos. Los botones de tus mensajes y los de las respuestas del asistente se configuran por separado.
- **Botones de la barra superior**: ve a Ajustes → General → Botones de la barra superior. Cada botón puede estar Fijado (siempre visible en la barra superior, sin tener que tocar ⋯), En ⋯ u Oculto. Mantén pulsado el control de la izquierda y arrástralo para cambiar el orden. Restaurar valores predeterminados devuelve todos los botones a su estado inicial.
- **Fuentes**: puedes usar una fuente para la interfaz y otra para las respuestas. En Ajustes → General → Fuentes importadas, importa un archivo ttf / otf / woff / woff2 y elígelo con Personalizada… en la fila correspondiente. Si la fuente no contiene algún carácter (por ejemplo, caracteres chinos en una fuente latina), se usan las fuentes integradas. El código y el terminal siempre usan la fuente monoespaciada integrada.
- **Prompts guardados**: guarda los prompts largos que envías a menudo y selecciónalos escribiendo / en el cuadro de texto. Consulta la sección Extensiones más abajo.
- **Accesos directos de la barra lateral**: usa Personalizar elementos fijados… al final de Más en la barra lateral.

Estas preferencias se guardan en los datos de la app, así que no se pierden al borrar la caché de WebView.

## Conversaciones

- **Intro envía el mensaje.** Si envías un mensaje mientras el asistente está ocupado, queda en cola. Toca ⚡ para intervenir en el turno en curso sin detenerlo.
- `/` abre los comandos de barra y `@` permite hacer referencia a un archivo. En otras apps, usa Compartir → HachiNeo para adjuntar archivos directamente.
- En la primera fila del menú ＋ junto al cuadro de texto están Adjuntar archivo, Hacer foto, Captura de pantalla y Explorar archivos. Antes de adjuntar las fotos, se ajusta su lado más largo a 2048 px. **Mantén pulsado Captura de pantalla para tomarla en 5 segundos**: mientras tanto, cambia a la app que quieras capturar y, cuando se tome la captura, volverás a HachiNeo.
- Las llamadas a herramientas se agrupan en una sola línea, como «3 pasos · completados». Tócala para ver cada paso. Los pasos que requieren tu intervención o que han fallado se despliegan automáticamente.
- Los **subagentes** tienen su propia tarjeta debajo de los pasos que los iniciaron. Hay una fila por subagente, con su estado, el número de pasos y lo que está haciendo. Toca una fila para ver sus pasos. En la parte inferior, el registro de mensajes muestra «quién → a quién · sobre qué». Las instrucciones y el informe de cada subagente se guardan en `.cccodroid/agents/`, dentro de la carpeta del proyecto. Toca «Instrucciones» o «Informe» para leerlos.
- Las rutas que aparecen en las respuestas se abren en el visor; los enlaces web se abren en el navegador de la app.
- Todos los mensajes tienen botones de acción. En los tuyos: copiar, reenviar, marcar y eliminar. En los del asistente: copiar, compartir, marcar y eliminar.
- Las tareas en segundo plano y la lista de tareas aparecen encima del cuadro de texto. Puedes detenerlas individualmente. Si hay varias tareas en segundo plano, se agrupan en una sola línea; tócala para desplegarlas.
- Las conversaciones que estaban en curso cuando se reinició la pasarela o el sistema cerró la app aparecen como «Interrumpida» en la lista. Abre la que quieras retomar y toca «Continuar». Cada conversación tiene su propio botón.
- **Títulos automáticos y cambio de nombre**: tras la primera respuesta de un chat nuevo, la pasarela elige un título en segundo plano y lo aplica unos segundos después. Puedes configurar o desactivar esta función en Título automático, dentro de Ajustes → Proveedor y modelo. Para cambiar el nombre de un chat, mantenlo pulsado en la lista (o toca ⋯ → Cambiar nombre). Los nombres que elijas nunca se sobrescriben.
- **Varios**: usa «Mover a Varios» en el menú de una sesión para quitar los chats que no necesitas tener a mano de la barra lateral y pasarlos al último grupo de la página Chats. Los chats fijados, los que están en curso y los que esperan tu confirmación siguen apareciendo en la barra lateral. Usa «Quitar de Varios» para devolver cualquier sesión a su sitio.
- En la página Chats puedes buscar en el contenido de los mensajes, aplicar filtros y exportar o importar archivos ZIP. Los chats eliminados permanecen en la papelera durante 30 días.

## Permisos y seguridad

| Modo | Comportamiento |
|---|---|
| Preguntarme (predeterminado) | Lee sin pedir permiso; pregunta antes de editar archivos, ejecutar comandos o conectarse a Internet |
| Aceptar ediciones | Edita sin preguntar, pero sigue pidiendo permiso para ejecutar comandos |
| Plan | Solo lee y planifica; actúa una vez que apruebas el plan |
| Automático | El modelo decide cuándo debe preguntar (experimental) |
| Denegar sin preguntar | Rechaza todo lo que requiera aprobación; pensado para ejecuciones sin supervisión |
| Permitir todo | Nunca pregunta; úsalo solo si confías plenamente en la tarea |

**Qué significa realmente «Permitir todo».** El asistente deja de pedir permiso y puede editar cualquier archivo o ejecutar cualquier comando directamente, incluso para eliminar datos, conectarse a Internet o enviar datos al exterior. El mayor riesgo no es el modelo en sí, sino lo que lee: las páginas web, los archivos descargados, los repositorios de terceros y las incidencias pueden ocultar instrucciones dirigidas a la IA (inyección de prompts) para que lea tus claves, cambie ajustes o suba archivos. En el modo «Preguntarme» puedes ver ese paso y denegarlo. Con «Permitir todo» pierdes ese control. Por eso:

- Actívalo solo para una tarea bien definida, cuando sepas qué archivos tocará, y vuelve al modo anterior al terminar.
- Déjalo desactivado cuando el asistente lea páginas web o repositorios que no conozcas, o archivos de origen desconocido.
- **Confirmar acciones sensibles** (siempre activo, no se puede desactivar) añade una comprobación de seguridad. Si el asistente va a leer claves o credenciales de inicio de sesión (.env, claves SSH, claves de API, el token de la pasarela, etc.), leer la pantalla o tocar elementos en otras apps, leer el portapapeles o compartir un archivo fuera de la app, te pedirá permiso en una tarjeta con borde rojo, incluso en el modo «Permitir todo». Si aparece y no has pedido esa acción, deniégala. Esta comprobación solo reconoce los casos más evidentes y puede eludirse deliberadamente, así que no la tomes como garantía al usar «Permitir todo».

- Las tarjetas de aprobación aparecen debajo de la herramienta que las necesita y una barra encima del cuadro de texto las mantiene a la vista. Puedes permitir la acción, permitirla siempre o denegarla, con un motivo opcional. Aprobar una solicitud no cambia el modo de permisos; para cambiarlo, ve a Ajustes.
- Si el asistente entra por su cuenta en el modo Plan mientras «Permitir todo» está activo, toca «Aprobar y mantener el modo actual» en la tarjeta del plan. Ese turno vuelve al modo anterior y el ajuste global no cambia.
- Si la app está en segundo plano, recibes una notificación cuando termina un turno o se necesita tu intervención. Desde la notificación solo puedes denegar una solicitud. Para aprobarla, vuelve a la app y lee el comando completo.
- Deslizar HachiNeo fuera de la vista de apps recientes cierra la app. Si no hay nada en ejecución, la pasarela se detiene, desaparece la notificación persistente y la pasarela no se vuelve a iniciar sola. Si hay un turno en ejecución, continúa y la pasarela se detiene al terminar. Una alarma del sistema sigue activando las tareas programadas a la hora prevista.
- Las claves se guardan en el directorio privado de la app. El inicio de sesión se realiza mediante el proceso oficial en el navegador; la app nunca accede a tus credenciales.

## Proyectos y tareas programadas

Un **proyecto** es una carpeta de trabajo con sus propias instrucciones (CLAUDE.md) y sus propios valores predeterminados de modelo, nivel de razonamiento y permisos. Las conversaciones iniciadas en un proyecto se ejecutan en esa carpeta y aplican sus instrucciones automáticamente.

- Barra lateral → Proyectos → Nuevo proyecto: crea una carpeta en el espacio de trabajo, usa una carpeta existente o clona un repositorio con git. Si usas una carpeta existente, las conversaciones que ya hayas iniciado allí se incorporan automáticamente.
- En la pantalla de bienvenida de una conversación nueva puedes elegir un proyecto. La etiqueta del proyecto aparecerá debajo del cuadro de texto.
- Mantén pulsada una conversación existente (o toca ⋯) y elige Mover a un proyecto. Su registro también se traslada.
- La barra de filtros de la página Chats permite mostrar un solo proyecto o únicamente las conversaciones creadas por tareas programadas (marcadas con un reloj).

Una **tarea programada** ejecuta el asistente en este dispositivo a la hora indicada. Como no hay nadie a quien preguntar, se deniega todo lo que necesite tu aprobación. Empieza con tareas de solo lectura durante unos días antes de darles más permisos.

- Programa la tarea a diario, semanalmente, mensualmente, cada pocas horas, una sola vez o mediante una expresión cron. El formulario muestra las dos próximas horas de ejecución a medida que lo editas.
- Para que solo te avise cuando haya novedades, indica al asistente que responda con una frase fija si no encuentra nada (por ejemplo, «Todo en orden») y configura las notificaciones en Solo si se encuentra algo.
- Puedes hacer que las tareas se ejecuten solo con Wi-Fi o mientras el dispositivo se carga, limitar el coste y la duración de cada ejecución y fijar un límite diario. Los endpoints personalizados de Gemini normalmente no informan del coste, así que los límites de coste no se les aplican.
- El temporizador está en la pasarela: las tareas se ejecutan a su hora tanto si la app está abierta como si está en segundo plano. Si el sistema cierra la app o el dispositivo está apagado, la ejecución se omite y, la próxima vez que abras la app, se aplica el ajuste Si se omite de la tarea. Nunca se recupera una ejecución sin avisar.

## Archivos, terminal y navegador

- **Archivos y visor**: edita y guarda el código en el mismo archivo. Si el archivo ha cambiado en el disco, se te pedirá confirmación antes de guardar. Puedes previsualizar directamente Markdown, imágenes, PDF y HTML. Las vistas de HTML se recargan cuando cambia el archivo. Los archivos UTF-16 y GBK se abren en modo de solo lectura para evitar que se dañen al guardarlos. Los archivos de Word y Excel se abren directamente; los archivos PPT y los .doc antiguos necesitan LibreOffice, que se instala al usarlo por primera vez.
- **Terminal**: admite varias pestañas e incluye una fila con las teclas Esc, Tab, Ctrl y las flechas. Sigue en ejecución aunque cierres el panel.
- **Navegador**: escribe `127.0.0.1:port` para abrir un servidor local. ↗ abre la página en el navegador del sistema. Las páginas de inicio de sesión siempre se abren allí.

## Pantallas grandes y pantalla dividida

La disposición depende del ancho de la ventana, no de la orientación:

- Estrecha: una columna; los archivos, el terminal y el navegador ocupan toda la pantalla.
- Ancha (≥ 840): el chat se muestra junto a un espacio de trabajo a la derecha. Arrastra el separador para ajustarlo y tócalo dos veces para restablecerlo.
- Más ancha (≥ 1000): la barra lateral queda acoplada a la izquierda y también puedes arrastrar su borde.

## Endpoints personalizados de Gemini

Además de iniciar sesión oficialmente en Google Antigravity, puedes usar una clave de API oficial de Gemini o un endpoint o proxy personalizado compatible con Gemini:

- **Google AI Studio (clave de API de Gemini)**: en Ajustes → Proveedor y modelo, elige «Clave de API de Gemini (AI Studio)» e introduce tu clave de API de Gemini.
- **Endpoint personalizado compatible con Gemini**: en Ajustes → Proveedor y modelo, elige «Endpoint personalizado compatible con Gemini» e introduce la URL base, la clave y el nombre del modelo predeterminado. **Puedes dejar vacía la URL de la lista de modelos**: la app consulta automáticamente `/v1beta/models` en el endpoint y, si encuentra una lista, puedes elegir modelos de ella. Si el proveedor no publica una lista, puedes escribir el nombre del modelo directamente.

**Plantilla de ejemplo** (no corresponde a un servicio real; sustituye los valores por los que te dé tu proveedor):

```text
URL base: https://proxy.example.com
Modelo predeterminado: gemini-3.8-flash
Modelo rápido: gemini-3.8-flash (opcional)
URL de la lista de modelos: https://proxy.example.com/v1beta/models (opcional)
Modelos adicionales (uno por línea):
gemini-4-neon 1m
gemini-3.8-flash 1m
Ventana de contexto: 1m (opcional; solo si el proveedor no indica su tamaño)
```

Tú eliges qué endpoints personalizados usar. La app no los verifica ni los recomienda. El operador puede ver tu clave, tu código y tus conversaciones, así que usa solo servicios en los que confíes y no uses cuentas compartidas ni revendidas.
- **Ventana de contexto**: introduce el tamaño que el proveedor admite realmente para ese modelo (`256k`, `1m` o un número entero), o déjala vacía (se mostrará «capacidad desconocida» y no habrá una línea de compactación predeterminada). Un número más alto no aumenta la capacidad del modelo: solo hace que la compactación llegue demasiado tarde.
- 401 suele indicar que la clave pertenece a otro proveedor o que contiene espacios de más. 429 indica que se ha alcanzado un límite de frecuencia o de cuota. Si el texto funciona pero las imágenes o las herramientas fallan, probablemente el modelo no las admite. Para aislar el problema, prueba en una conversación nueva que solo use texto.

## Extensiones

- **Módulos del kit de herramientas**: instala o quita módulos según los necesites. Cada módulo indica para qué sirve, cuánto ocupa y qué lo usa. Si escribes en el terminal un comando que no está instalado, se te indica qué módulo lo incluye.
- **Componentes**: herramientas de gran tamaño como Chromium, Blender, Godot, LibreOffice, llama.cpp, controladores de GPU y bots de QQ (NapCat / SnowLuma nativos), que se instalan cuando los necesitas. Antes de instalarlos se verifican sus firmas. Cada componente incluye una habilidad que enseña al asistente a usarlo.
- **Prompts guardados**: crea uno en Prompts guardados, en la página Extensiones. Dale un nombre (por ejemplo, issue) y escribe el texto que se enviará al asistente. Luego escribe `/issue your details` en el cuadro de texto y el texto que sigue al nombre sustituirá a `$ARGUMENTS`. Un prompt puede aplicarse a todos los proyectos o solo al actual, y la pasarela lo expande automáticamente al enviarlo a Antigravity.
- **Complementos, habilidades y MCP**: añádelos, edítalos y gestiónalos en la página Extensiones. Mantén pulsada una entrada de MCP o tócala dos veces para editarla directamente. Nunca se muestran los valores de los tokens, solo sus nombres. Los cambios se aplican a partir del siguiente mensaje. Más → Capacidades muestra todo lo que el asistente puede usar en el turno actual.
- **pkg**: en el terminal, `pkg install rust` instala paquetes del repositorio de Termux; `pkg verified` muestra los que se han probado en el dispositivo.

## Shizuku y permisos del sistema

- Ve a Ajustes → Dispositivo y permisos → Instalar y activar. Se activa mediante la depuración inalámbrica sin necesidad de un ordenador y vuelve a activarse al reiniciar. Si ya tienes **Sui** (un módulo de Magisk / KernelSU), basta con conceder permiso a HachiNeo en Sui. No necesitas la app Shizuku.
- Una vez activado, el terminal y el asistente pueden ejecutar `priv '<command>'` como usuario del shell. Cada llamada queda anotada en el Registro de comandos con privilegios.
- **Los comandos con privilegios necesitan tu aprobación.** Solo los comandos de lectura, como `dumpsys <service>`, `pm list` y `settings get`, se ejecutan de inmediato. Para cualquier otro, HachiNeo muestra un diálogo con el comando exacto y solo lo ejecuta si lo permites. Si HachiNeo no está en primer plano o ya hay otro comando pendiente de aprobación, el comando se deniega. Por ello, una tarea que dejes en segundo plano se detiene al llegar a su primer comando con privilegios. Puedes flexibilizar la confirmación de las siguientes formas, de la más limitada a la más amplia:
  - «Permitir y no volver a preguntar por este comando durante 10 minutos»: solo se aplica a ese comando exacto.
  - Marca «Permitir todos los comandos con privilegios posteriores en esta sesión» antes de aprobarlo. No se volverá a pedir confirmación en esa sesión y podrá continuar en segundo plano. El permiso se restablece al reiniciar la app y nunca se aplica a las tareas programadas.
  - Ajustes → Dispositivo y permisos → «Dejar de confirmar uno por uno los comandos con privilegios (bajo tu responsabilidad)»: todos los comandos con privilegios se ejecutan directamente. Al activarlo se muestra un aviso: cualquier daño causado por un comando incorrecto, un error del modelo o un script inyectado es responsabilidad tuya.
  - Elijas la opción que elijas, los comandos que afectan a HachiNeo o a Shizuku / Sui se detectan y requieren confirmación cuando es posible, pero no se pueden detectar en todos los casos (por ejemplo, si se ocultan en un archivo de script).
- **Herramientas del dispositivo** (desactivadas de forma predeterminada): permiten al asistente publicar notificaciones, usar el portapapeles y compartir archivos. Para leer la pantalla y tocar elementos en ella se necesita el permiso de accesibilidad, que puede activarse solo mientras se usa la función.
- **Gestor de memoria** (desactivado de forma predeterminada): detiene las apps en segundo plano que no están en tu lista de apps permitidas antes de iniciar tareas exigentes. En el terminal, usa `cc-mem run -- <command>`.

## Actualizaciones y reparación

- **Actualización automática** (activada de forma predeterminada): Antigravity CLI (agy) descarga e instala actualizaciones automáticamente por Wi-Fi. Si hay una versión nueva de la app, se verifica su firma y después se te ofrece instalarla. Las actualizaciones del kit de herramientas se descargan por Wi-Fi y se aplican la próxima vez que abras la app.
- El kit de herramientas puede obtenerse de GitHub o de un archivo local (HachiNeo no tiene servidor espejo). Si una fuente deja de responder, la otra retoma el proceso donde se quedó. Todo se comprueba con los hashes incluidos en el APK.
- Antes de sustituir nada, se verifican las actualizaciones con el manifiesto de la versión. Si se interrumpe una actualización, se completa o se revierte la próxima vez que abras la app.
- El Historial de reparaciones, en Ajustes → Solución de problemas, registra todas las instalaciones, comprobaciones y reparaciones.
- **Dos paquetes de instalación**: el habitual, `hachineo.apk`, tiene SDK 28 como objetivo y funciona en la mayor variedad de dispositivos. `hachineo-36.apk` tiene SDK 36 como objetivo y está pensado para teléfonos más recientes cuyo sistema rechaza apps con un SDK objetivo antiguo. Ambos ofrecen las mismas funciones y comparten los datos. Puedes cambiar de paquete en cualquier momento desde Ajustes → Actualizaciones → Paquete de instalación. Si el sistema rechaza alguna vez la versión para SDK 28, la app lo recuerda y a partir de entonces solo instala actualizaciones para SDK 36. Ya no podrás elegir la versión para SDK 28. En la versión para SDK 36, los programas del kit de herramientas se ejecutan mediante el cargador del sistema. Por eso, algún programa que busque sus datos a partir de su propia ruta podría no funcionar correctamente. Si te ocurre, notifícalo.

## Problemas conocidos

- Resuelto · Todos · **La entrada en pinyin no llega al cuadro de texto al abrir la app por primera vez**: ya está resuelto. En versiones antiguas, toca fuera del cuadro de texto y vuelve a tocarlo.
- Solución alternativa · Todos · **No se puede desplazar el contenido en ninguna pantalla**: es un error de WebView del sistema. La app lo detecta y se recupera en un segundo aproximadamente, restaurando el texto sin enviar. Si no ocurre, mantén pulsado durante aproximadamente un segundo el título de la barra superior (el nombre de la conversación). El título se atenúa, el teléfono vibra brevemente y comienza la recuperación.
- Solución alternativa · Red Magic / Nubia · **La app se bloquea tras unos 90 s en segundo plano**: ve a Información de la aplicación → Uso de batería, permite la actividad en segundo plano y habilita el inicio automático.
- Solución alternativa · Xiaomi / OPPO / vivo / Huawei · **El sistema cierra apps en segundo plano de forma agresiva**: configura el ahorro de batería en Sin restricciones, permite el inicio automático y bloquea la tarjeta de la app en la vista de apps recientes.
- Solución alternativa · ZUI · **«Pantalla dividida no compatible»**: la lista de bloqueo de la pantalla dividida del sistema no está actualizada. Reinstala la app sobre la versión existente o reinicia el dispositivo.
- En investigación · Todos · **La barra superior muestra «UI script error: Script error.»**: cuando falla un fragmento de código que el shell de Android ejecuta en la página, WebView solo devuelve esa línea, de modo que no se puede saber de dónde viene. Ahora se muestra «<punto de entrada>: <motivo>», así que basta con una captura de pantalla para localizar el fallo. Por lo general, la app sigue funcionando.
- En investigación · Samsung · **La app se queda en «Esperando a la pasarela…» al abrirla**: se ha notificado una vez. La pasarela sí estaba en ejecución y la app se abrió al cabo de dos o tres minutos. La causa sigue en investigación. En lugar de quitar la app de la vista de apps recientes y volver a abrirla, espera un poco más. Cuando se abra, envía un paquete de diagnóstico desde Ajustes → Solución de problemas.
- En investigación · Red Magic · **Las conversaciones nuevas fallan con «Failed to fetch» al volver a abrir la app**: se pierde la conexión con la pasarela y se recupera al reiniciar el teléfono. El problema sigue en investigación. Si te ocurre, envía un paquete de diagnóstico desde Ajustes → Solución de problemas.
- En investigación · Sin Snapdragon · **Componentes de GPU no disponibles**: la mayoría requiere Snapdragon. Las GPU Mali, como las de MediaTek, pueden usar gpu-driver-mali. Exynos y Kirin aún no son compatibles.

## Solución de problemas

Empieza por Ajustes → Solución de problemas → Registros de comprobación y consulta después el Historial de reparaciones. Si eso no ayuda, envía un paquete de diagnóstico a quien te esté ayudando o usa Informar en GitHub. Los datos del dispositivo, del sistema y los resultados de las comprobaciones automáticas se incluyen automáticamente. Las claves y tus mensajes se excluyen.

Para restringir temporalmente los permisos o diagnosticar problemas con los comandos personalizados y las herramientas del dispositivo, activa el **Modo seguro** en Ajustes → Comportamiento de Antigravity. Los permisos vuelven al modo predeterminado (Preguntarme) y se suspenden las herramientas integradas del dispositivo y la expansión de comandos personalizados hasta que desactives el modo. No se modifican los archivos locales.
