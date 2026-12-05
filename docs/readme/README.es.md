<!-- translated-from: README.md @ 8c8d2fca6150 -->

<div align="center">

<img src="../media/logo.png" alt="Mika" width="88" />

# Mika

**El asistente de IA que vive en tu móvil: dile una frase y lo deja hecho en segundo plano.**

Maneja apps, navega por la web, ejecuta código, crea imágenes y vídeos, contesta y hace llamadas, y lee y escribe los datos de tu móvil. Trabaja en una pantalla oculta en segundo plano, así que puedes seguir usando el móvil con normalidad.

<a href="https://github.com/wangzan101/Mika/releases/latest"><img src="https://img.shields.io/badge/Descargar%20APK-Android%2010%2B-2ea043?style=for-the-badge&logo=android&logoColor=white" alt="Descargar APK" /></a> <a href="#empieza-en-tres-pasos"><img src="https://img.shields.io/badge/Empezar-↓-555?style=for-the-badge" alt="Empezar" /></a> <a href="../README.en.md"><img src="https://img.shields.io/badge/Documentaci%C3%B3n-Gu%C3%ADa-555?style=for-the-badge" alt="Documentación" /></a>

<a href="https://github.com/wangzan101/Mika"><img src="https://img.shields.io/github/stars/wangzan101/Mika?style=flat&logo=github&label=Star&color=FFD700" alt="Star" /></a> <a href="https://github.com/wangzan101/Mika/releases"><img src="https://img.shields.io/github/downloads/wangzan101/Mika/total?label=descargas&color=2ea043" alt="descargas" /></a> <a href="https://github.com/wangzan101/Mika/releases/latest"><img src="https://img.shields.io/github/v/release/wangzan101/Mika?include_prereleases&label=versi%C3%B3n" alt="versión" /></a> <a href="https://trendshift.io/repositories/326940#achievements"><img src="https://img.shields.io/badge/Trendshift-%231%20en%20Kotlin%2C%20diario%20y%20semanal-555" alt="Trendshift" /></a>

<sub>Código abierto y gratis · Sin servidor · Sin root</sub>

<img src="../media/readme/hero.webp" width="100%" alt="Animación de presentación de Mika: empieza con el logo de Mika y la frase «el asistente de IA que vive en tu móvil»; luego dices «compara tres teterías de bubble tea cercanas y hazme una tabla» y sigues usando el móvil mientras Mika abre una app de comida a domicilio en su pantalla en segundo plano, compara los locales uno a uno y te devuelve una tabla; luego tres grabaciones de pantalla reales: comparar dos móviles en la web en una tabla, guardar en Dianping tres cafeterías vistas en Xiaohongshu y hacer un gráfico de una factura; al final, los ocho tipos de cosas que puede hacer" />

[English](../../README.md) · [简体中文](README.zh-CN.md) · [繁體中文](README.zh-Hant.md) · [日本語](README.ja.md) · [한국어](README.ko.md) · Español · [Türkçe](README.tr.md) · [Tiếng Việt](README.vi.md) · [Português](README.pt.md) · [Русский](README.ru.md) · [Bahasa Indonesia](README.id.md) · [العربية](README.ar.md) · [فارسی](README.fa.md)

<sub>Esta versión en español es una traducción del README en inglés. Si ves algo que suena raro o que no coincide con el original, te agradecemos que lo corrijas con un PR.</sub>

</div>

<table>
<tr>
<td align="center" width="20%" valign="top">📱<br/><b>No te quita la pantalla</b><br/><sub>Trabaja en una pantalla aparte en segundo plano mientras usas el móvil</sub></td>
<td align="center" width="20%" valign="top">🧩<br/><b>Funciona con cualquier app</b><br/><sub>Lee la pantalla y encuentra los botones como una persona, sin integraciones por app</sub></td>
<td align="center" width="20%" valign="top">📲<br/><b>Instalar y listo</b><br/><sub>Un solo APK: sin root y sin ordenador conectado todo el rato</sub></td>
<td align="center" width="20%" valign="top">🔒<br/><b>Tus datos se quedan en tu móvil</b><br/><sub>No hay servidor de Mika; solo habla con el modelo que elijas</sub></td>
<td align="center" width="20%" valign="top">🧠<br/><b>Mejora con el uso</b><br/><sub>Recuerda tus preferencias y convierte las tareas terminadas en habilidades</sub></td>
</tr>
</table>

## Qué puede hacer por ti

Basta con decirlo. Todo lo de abajo son grabaciones de pantalla o capturas reales de un móvil de pruebas.

<sub>Varias demos usan apps populares en China: WeChat es allí la principal app de mensajería, Meituan sirve para pedir comida a domicilio, y Xiaohongshu (RED) y Dianping sirven para encontrar sitios a los que ir. Mika no depende de ellas: funciona con cualquier app o sitio web de tu móvil.</sub>

<table>
<tr>
<th colspan="2" align="center">📱 Maneja cualquier app</th>
<th align="center">🌐 Navega por la web</th>
</tr>
<tr>
<td align="center" valign="top" width="33%"><img src="../media/readme/app-capsule-order.webp" width="220" alt="Mientras ves un vídeo, tocas la cápsula y dices «pide en Meituan la misma comida que la última vez»; Mika abre Meituan en la pequeña vista en directo de la cápsula, encuentra ese restaurante y se detiene antes de pagar para esperarte; el vídeo no se pausa en ningún momento" /><br/><b>«Pide en Meituan la misma comida que la última vez»</b><br/><sub>Se lo dices desde la cápsula mientras ves un vídeo; se detiene antes de pagar para que des el visto bueno</sub></td>
<td align="center" valign="top" width="33%"><img src="../media/readme/app-ask-screen-save.webp" width="220" alt="Mirando una lista de cafeterías en Xiaohongshu, tocas la cápsula, preguntas sobre esta pantalla y dices «guarda las tres primeras en Dianping»; Mika abre Dianping en segundo plano y las guarda una a una" /><br/><b>«Guarda las tres primeras en Dianping»</b><br/><sub>«Preguntar sobre esta pantalla» en una lista de Xiaohongshu; busca y guarda cada sitio</sub></td>
<td align="center" valign="top" width="33%"><img src="../media/readme/web-compare-phones.webp" width="220" alt="El navegador en segundo plano recorre páginas web y en el chat aparece una tabla comparativa de dos móviles" /><br/><b>«Compara el iPhone 17 Pro y el Xiaomi 17 Pro en una tabla»</b><br/><sub>Lee webs oficiales y análisis en el navegador en segundo plano; con fuentes</sub></td>
</tr>
<tr>
<th colspan="2" align="center">🧮 Archivos y cálculo</th>
<th align="center">🎨 Imágenes y vídeos</th>
</tr>
<tr>
<td align="center" valign="top"><img src="../media/readme/files-bill-chart.webp" width="220" alt="Envías una factura y Mika ejecuta Python para dibujar un gráfico de gastos" /><br/><b>«¿En qué se me fue el dinero el mes pasado? Hazme un gráfico»</b><br/><sub>Ejecuta Python en el móvil y responde con un gráfico y algunas conclusiones</sub></td>
<td align="center" valign="top"><img src="../media/readme/files-receipts-pdf.webp" width="220" alt="Elige de la galería las fotos de recibos de este mes y las junta en un solo PDF en el chat" /><br/><b>«Junta en un PDF las fotos de recibos de este mes»</b><br/><sub>Elige los recibos de la galería y envía el PDF al chat</sub></td>
<td align="center" valign="top"><img src="../media/readme/gen-poster.webp" width="220" alt="En el chat aparece un póster beis con estilo de invitación para un club de lectura, con un PNG para el móvil y un PDF A4 para imprimir" /><br/><b>«Haz un póster para el club de lectura de este fin de semana»</b><br/><sub>Y además un PDF A4 listo para imprimir</sub></td>
</tr>
<tr>
<th align="center">📞 Contesta y hace llamadas</th>
<th align="center">🗂️ Datos del móvil</th>
<th align="center">⏰ Automatización</th>
</tr>
<tr>
<td align="center" valign="top"><img src="../media/readme/phone-auto-answer.webp" width="220" alt="La pestaña de contestar de las llamadas con IA: la respuesta automática está en espera, con ajustes de a quién contestar, cuánto esperar, a quién contestas siempre tú, el saludo y las instrucciones para la IA" /><br/><b>Contesta llamadas por ti y llama para resolver cosas</b><br/><sub>Al colgar recibes un resumen y las tareas pendientes</sub></td>
<td align="center" valign="top"><img src="../media/readme/data-app-usage.webp" width="220" alt="Al preguntarle qué apps se usaron más en los últimos 7 días, Mika lee directamente las estadísticas de uso del móvil y las ordena en segundos" /><br/><b>«¿Qué apps he usado más en los últimos 7 días?»</b><br/><sub>Sin abrir ninguna app, ordenadas en segundos</sub></td>
<td align="center" valign="top"><img src="../media/readme/auto-daily-issues.webp" width="220" alt="Dices «cada mañana a las 8, revisa los issues nuevos de wangzan101/Mika en GitHub, quédate con los bugs y ordénalos»; Mika acuerda contigo el criterio de orden y confirma una tarea programada que se ejecuta cada día a las 08:00" /><br/><b>«Cada día a las 8, revisa los issues nuevos y ordena los bugs»</b><br/><sub>Crea una tarea programada que se ejecuta puntual</sub></td>
</tr>
</table>

También puedes decir:

- **Apps**: «Resume de qué se habló hoy en el grupo»; configura Mika como asistente digital predeterminado y mantén pulsado el botón de encendido para llamarlo con la pantalla actual <sub>(funciona con cualquier app, sin root ni integraciones por app; inicios de sesión, códigos de verificación y pagos te los deja a ti)</sub>
- **Web**: «Mira qué opina la gente de estos auriculares y resume pros y contras», «Descarga el PDF de este artículo y tradúcelo al español» <sub>(un navegador integrado de tipo escritorio que mantiene la sesión, descarga y sube archivos)</sub>
- **Archivos**: «Transcribe esta grabación y conviértela en un acta de la reunión», «Junta en una sola hoja de Excel las tablas de estas capturas» <sub>(cada conversación tiene un sandbox de Linux que ejecuta Python, Node y shell)</sub>
- **Crear**: envías una foto, «cambia el fondo por una playa»; «haz un vídeo de 5 segundos con esta foto» <sub>(imágenes con OpenAI o Gemini, vídeos con Volcengine Ark Seedance, todo con tu propia clave)</sub>
- **Llamadas**: «Llama al técnico y pregúntale a qué hora puede venir mañana a arreglar el aire acondicionado»; después de una llamada, redacta un mensaje de seguimiento <sub>(voz en tiempo real con OpenAI Realtime o Volcengine Ark Doubao)</sub>
- **Datos del móvil**: «Pasa la reunión de mañana a las 4 y avisa por SMS a todos los invitados», «¿Cuál era el código de verificación de hace un momento?», «Activa No molestar y desactívalo mañana a las 7» <sub>(te pregunta antes de borrar algo o enviar un SMS)</sub>
- **Automatización**: «Haz mis check-ins diarios en estas apps de compras, y a partir de ahora cada día a las 8», «Avísame cuando esto baje más de 50 dólares»

## Llámalo desde cualquier sitio

<table>
<tr>
<td align="center" width="26%"><img src="../media/readme/remote-wechat.webp" width="180" alt="En WeChat le envías a Mika «mira cuántas estrellas tiene wangzan101/Mika en GitHub y mándame una captura»; Mika lo comprueba en segundo plano y devuelve el texto y la captura a WeChat" /><br/><b>¿Fuera de casa? Envía una frase por WeChat</b><br/><sub>Los resultados vuelven a WeChat; Feishu también funciona</sub></td>
<td align="center" width="74%"><img src="../media/readme/remote-computer.webp" width="700" alt="A la izquierda, Claude en un ordenador encarga una tarea con una frase; a la derecha, Mika en el móvil abre un gráfico de ventas de SUV en su pantalla en segundo plano, y el resultado vuelve al ordenador" /><br/><b>Los agentes de IA de tu ordenador pueden encargarle tareas</b><br/><sub>Una frase en Claude Code o Codex y se hace en el móvil (<a href="../computer.en.md">usar Mika desde un ordenador</a>)</sub></td>
</tr>
</table>

| Desde | Cómo |
|---|---|
| **Cápsula flotante** | En cualquier app, toca la cápsula y elige **Preguntar sobre esta pantalla** para enviarle lo que estás viendo: «¿qué le respondo?», «guarda estos sitios»; también puedes escribir o hablar |
| **Mantener pulsado el botón de encendido** | Con Mika como asistente digital predeterminado, mantenlo pulsado para llamarlo con la pantalla actual adjunta |
| **Llamadas** | Contesta y hace llamadas por ti, y luego redacta un resumen y mensajes de seguimiento |

## Empieza en tres pasos

1. **Instálalo**: descarga el APK desde [Releases](https://github.com/wangzan101/Mika/releases/latest).
2. **Conecta un modelo**: en Ajustes › Modelo, introduce una clave de API o simplemente inicia sesión con una cuenta de ChatGPT, xAI u OpenRouter ([modelos e inicio de sesión](../models.en.md)). Los modelos se cobran a los precios del proveedor; Mika en sí es gratis.
3. **Para que maneje apps del móvil**: sigue el asistente «Set up phone control» de los ajustes y empareja la depuración inalámbrica una sola vez ([guía de configuración](../setup-guide.en.md)). Si solo quieres chatear, navegar y trabajar con archivos, puedes saltarte este paso.

Después, prueba a decirle: «Pon alarmas mañana a las 9:40 y a las 10:00».

> 💡 ¿Tienes un ordenador a mano? Envía esta frase al agente de IA de tu ordenador y lo instalará todo por ti:<br/>
> `Sigue los pasos de https://github.com/wangzan101/Mika/blob/main/docs/install-with-agent.en.md para instalar Mika en el móvil Android conectado por USB.`

### Remote Compute Sandbox (BYO-VPS)

```bash
curl -fsSL https://raw.githubusercontent.com/liuanasd/mika/main/sandbox-server/install.sh | sudo bash
```

See [sandbox-server/README.md](../../sandbox-server/README.md).

## Y más

<table>
<tr>
<td align="center" width="25%"><img src="../media/readme/skip-splash-ad.webp" width="150" alt="Un anuncio de inicio se salta automáticamente" /><br/><sub>Anuncios de inicio, saltados en un abrir y cerrar de ojos</sub></td>
<td align="center" width="25%"><img src="../media/readme/ask-screen-reply.webp" width="150" alt="Llega un SMS; tocas la cápsula y preguntas sobre esta pantalla, «¿qué le respondo?», y Mika sugiere respuestas para varios casos" /><br/><sub>Preguntar sobre esta pantalla: «¿qué le respondo?»</sub></td>
<td align="center" width="25%"><img src="../media/readme/teach-skill.webp" width="150" alt="Enseñas a Mika a consultar un ranking de ventas de SUV en una app de coches; tras una demostración, convierte los pasos en una habilidad" /><br/><sub>Enséñaselo una vez y lo aprende</sub></td>
<td align="center" width="25%"><img src="../media/readme/memory-preference.webp" width="150" alt="Dices «a partir de ahora, el café siempre con poco hielo» y aparece una nueva preferencia en la página de memoria" /><br/><sub>Dilo una vez y lo recordará siempre</sub></td>
</tr>
</table>

- **Háblale mientras trabaja**: añade, corrige o detén la tarea en cualquier momento; después de pararla, di «sigue» y continúa donde lo dejó.
- **Tareas guardadas y de varios pasos**: guarda lo que dices a menudo como plantillas con huecos; encadena varios pasos y los hará en orden.
- **Mantén pulsado para hablar**: el reconocimiento de voz del propio móvil, más de una decena de proveedores de voz o un paquete de voz sin conexión.
- **Extensiones**: servidores MCP (Notion, GitHub y más, con configuración guiada) y plugins; un bot de Feishu ([Feishu](../feishu.en.md)).
- **Mira cada paso**: repasa qué tocó y qué escribió en cada paso; consumo de tokens por día y por proveedor.

Por defecto, Mika funciona en **modo Preguntar**: solo te consulta antes de gastar dinero (hacer pedidos, pagar) y todo lo demás lo hace sin más. También puedes cambiar al **modo Autónomo** ([Preguntar y Autónomo](../modes.en.md)). Para los detalles de cada función, consulta las [funciones en detalle](../features.en.md).

<details>
<summary>Apps y sitios web con conocimiento de uso integrado (los que no aparecen también funcionan)</summary>

La lista completa está en la sección [And more](../../README.md#and-more) del README en inglés y se actualiza sola a medida que cambia el conocimiento integrado.

</details>

<details>
<summary>Proveedores de modelos compatibles</summary>

Los proveedores predefinidos y los tipos de API a los que se puede conectar con «Custom» aparecen en la sección [And more](../../README.md#and-more) del README en inglés, que se actualiza sola a partir del código.

También puedes prescindir de la clave e iniciar sesión con una cuenta de ChatGPT (Plus / Pro), xAI / Grok u OpenRouter. Los pasos para añadir un modelo y lo que conviene saber de cada inicio de sesión están en [modelos e inicio de sesión](../models.en.md).

</details>

## En qué móviles funciona

El chat, la web y los archivos funcionan desde Android 10; manejar apps requiere Android 12, y **se recomienda Android 14+**. ¿No sabes si tu móvil da la talla? Ejecuta Ajustes › Recuperación y reparación › **Autocomprobación de compatibilidad**: tarda alrededor de un minuto, y puedes [enviarnos el resultado](https://github.com/wangzan101/Mika/issues/new?template=device-report.yml) con un toque.

<details>
<summary>Requisitos detallados</summary>

| | Requisito |
|---|---|
| Chat, web, archivos | Android 10 o posterior |
| Manejar apps del móvil | Android 12 o posterior; **se recomienda Android 14+** (la pantalla en segundo plano tiene su propio foco, así que no interfiere cuando escribes en la pantalla principal, y las tareas de distintas conversaciones pueden ejecutarse a la vez) |
| Sandbox de Linux | Dispositivos arm64 |
| Llamadas con IA | Depende del audio de llamadas del móvil; en algunos modelos la otra persona no oye a la IA |

</details>

## Privacidad y seguridad

- **No hay ningún servidor de Mika**: lo que dices y lo que hay en tu pantalla solo se envía al proveedor de modelos que tú configuras; las claves de API y los recuerdos se guardan cifrados en el móvil, las conversaciones y los registros de ejecución se quedan en el dispositivo, y para buscar actualizaciones solo se contacta con GitHub.
- La memoria solo guarda las preferencias y formas de hacer las cosas que le has indicado claramente, y puedes verlas, editarlas o borrarlas; nunca guarda contraseñas, códigos de verificación ni números de tarjeta.
- Manejar automáticamente apps y sitios web de terceros puede ir en contra de sus condiciones de uso, así que decide tú. Para lo importante, usa el modo Preguntar y revisa los resultados ([aviso legal](../disclaimer.en.md)).

<details>
<summary><b>Preguntas frecuentes</b></summary>

**¿La depuración inalámbrica se desactiva sola?** Android la desactiva al cambiar de Wi-Fi o al reiniciar. Si se lo permites, Mika la vuelve a activar por su cuenta; si aun así no conecta, vuelve a «Set up phone control» y empareja de nuevo.

**¿No encuentras la depuración inalámbrica en tu móvil?** Algunos sistemas no la incluyen. En ese caso puedes iniciar el asistente del móvil desde un ordenador por USB; consulta la [guía de configuración](../setup-guide.en.md).

**¿Hay pantallas que no se pueden leer ni capturar?** Las pantallas de pago o de introducción de contraseñas bloquean las capturas, así que Mika te pide que te encargues tú.

**¿Puedo usar un modelo que se ejecuta en mi propio ordenador?** Sí: elige «Custom» como proveedor e introduce su dirección en tu red local.

**¿La app está en español?** Sí. La interfaz está en español, inglés, árabe, persa, chino simplificado, chino tradicional, japonés, coreano, portugués, ruso, indonesio, turco y vietnamita, sigue el idioma del sistema y se puede cambiar en Ajustes › Idioma. El conocimiento integrado sobre apps y sitios web está escrito en chino, pero eso no te limita: el modelo lo entiende sin problema y puedes hablarle a Mika en español.

**¿De dónde vienen las actualizaciones?** Solo de los [Releases](https://github.com/wangzan101/Mika/releases) de este repositorio; también puedes actualizar desde la app en Acerca de Mika › Buscar actualizaciones.

Hay más respuestas en las [preguntas frecuentes](../faq.en.md).

</details>

## Cómo funciona

El asistente del móvil se inicia mediante la depuración inalámbrica (se empareja una sola vez) y abre las apps en una pantalla virtual aparte; Mika lee la estructura de la interfaz, mira una captura cuando eso no basta y decide qué tocar a continuación. El diseño completo está en las [notas de arquitectura](../dev/architecture.md).

<details>
<summary>Diagrama</summary>

```mermaid
flowchart LR
    you["Lo que dices"] --> mika["Mika<br/>(en tu móvil)"]
    mika <--> model["El proveedor de modelos que elijas"]
    mika --> screen["Pantalla en segundo plano<br/>asistente del móvil + accesibilidad"] --> apps["Apps del móvil"]
    mika --> web["Navegador integrado"] --> sites["Sitios web"]
    mika --> data["Datos del móvil<br/>SMS, calendario, contactos…"]
    mika --> box["Sandbox de Linux"]
    mika --> call["Llamadas<br/>voz en tiempo real"]
```

</details>

## Comunidad y contribuciones

- **Documentación**: toda la documentación y un orden de lectura sugerido están en el [índice de documentación](../README.en.md)
- **Comunidad**: únete al [chat de grupo en X](https://x.com/i/chat/group_join/g2116926829198246025/48B52j5svL); para escribir al autor por WeChat, escanea el código QR de la app en Acerca de Mika › Contactar con el autor (menciona «Mika» en la solicitud)
- **Sigue al autor**: X [@wangzan101](https://x.com/wangzan101)
- **Informa de un problema**: [abre un issue](https://github.com/wangzan101/Mika/issues/new/choose); en la app, Acerca de Mika › Enviar comentarios permite adjuntar información de diagnóstico
- **Contribuye**: lo más fácil para empezar es añadir conocimiento de uso para una app o un sitio web (texto plano, sin programar); las contribuciones de código también son bienvenidas, consulta la [guía de contribución](../../.github/CONTRIBUTING.md)

<p align="center">⭐ Si Mika te ahorra tiempo, dale una estrella: ayuda a que más gente lo encuentre.</p>

## Star History

<a href="https://star-history.com/#wangzan101/Mika&Date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=wangzan101/Mika&type=Date&theme=dark&v=20261125-2135" />
    <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=wangzan101/Mika&type=Date&v=20261125-2135" width="600" />
  </picture>
</a>

## Colaboradores

Gracias a todas las personas que han ayudado a construir Mika:

<a href="https://github.com/wangzan101/Mika/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=wangzan101/Mika&max=100&columns=12" alt="Contributors" />
</a>

## Licencia

[Apache-2.0](../../LICENSE) · [NOTICE](../../NOTICE) · [Componentes de terceros](../../licenses/THIRD_PARTY_NOTICES.md)
