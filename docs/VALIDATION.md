# Validación de la consolidación local

Fecha: 29/11/2026.

## Estado de las pruebas de navegador

Se retiraron Node.js, los manifiestos de dependencias y las pruebas de
Playwright con su auxiliar de datos sintéticos. El proyecto ya no incluye
esas herramientas ni comandos para ejecutarlas. Los resultados de navegador
de la consolidación son históricos, anteriores a la retirada; no
representan pruebas ejecutadas nuevamente después de ese cambio.

Tras la retirada se comprobó la ausencia de los manifiestos, la carpeta de
dependencias y los dos scripts retirados, así como la existencia de los recursos
locales enlazados por los tres HTML. La revisión del código web propio y sus
scripts no encontró dependencias de Node.js. Son comprobaciones estáticas;
no se repitieron las pruebas de comportamiento en el navegador.
