# Puente HTTPS para consolas 26.70+

Desde Minecraft **26.70** (diciembre de 2026) las consolas solo entran por
dirección a servidores que contestan por **HTTPS con un certificado de
confianza**. Muchos servidores solo contestan por HTTP, y entonces la consola
sale de la partida LAN pero da error al llegar («NetherNet», «Door»,
`InitialConnection-115`).

Este puente se aloja en tu cuenta gratuita de **Cloudflare Workers**, que ya
pone el certificado. Solo pasa al servidor las dos peticiones con las que
empieza la conexión. **La partida no pasa por él**: va directa entre la consola
y el servidor.

## Crearlo (una sola vez)

1. Crea una cuenta gratis en <https://dash.cloudflare.com/sign-up>.
2. Entra en **Workers & Pages** (o «Compute») → **Create** → **Worker**. Ponle
   un nombre, por ejemplo `hardlands`, y pulsa **Deploy**.
3. Pulsa **Edit code**, borra todo lo que haya y pega el contenido de
   [`src/index.js`](src/index.js). Pulsa **Deploy**.
4. Abre la dirección del Worker (`https://hardlands.TU-USUARIO.workers.dev`).
   Tiene que decir **FUNCIONA** y el nombre del servidor.
5. Copia esa dirección en la app de Android, en **Puente HTTPS**.

También se puede desplegar con el botón (pide conectar tu cuenta de GitHub):

[![Deploy to Cloudflare](https://deploy.workers.cloudflare.com/button)](https://deploy.workers.cloudflare.com/?url=https://github.com/Andrese321/Minecraft-connection-to-external-servers/tree/ccr-a38cdac2-i9pjwq/puente)

## Usarlo con otro servidor

Por defecto lleva a `172.96.172.240:25776`. Para cambiarlo, en el Worker:
**Settings → Variables and Secrets → Add**, nombre `TARGET`, valor `ip:puerto`.
Cada puente lleva a un solo servidor, a propósito: así nadie puede usarlo para
llegar a otros sitios.

## Qué se ha comprobado

- Un cliente NetherNet ([go-nethernet](https://github.com/df-mc/go-nethernet))
  se conecta a través del puente a un servidor que solo tiene HTTP, con el
  puente ejecutándose en `workerd`, el motor de Cloudflare Workers.
- Una **PS5 con Minecraft 26.71** entra por el puente en un servidor que solo
  tiene HTTP, y sigue jugando con la app del teléfono cerrada (23 de diciembre
  de 2026). No se ha probado en Xbox ni en Switch.
