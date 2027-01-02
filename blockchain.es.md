# Bigt-ai: Una Cadena de Bloques Multicapa Escalable

## Cómo Funciona Bigt-ai

Bigt-ai combina dos tecnologías:

- Un **DAG (Grafo Acíclico Dirigido)** que permite procesar muchas transacciones
  simultáneamente para alta velocidad.
- Una **cadena faro de Prueba de Participación (PoS)** que confirma periódicamente esas
  transacciones y las hace permanentes.

Piense en el DAG como una autopista que mueve el tráfico rápidamente, mientras que la cadena
faro actúa como una autoridad de tránsito que certifica periódicamente que todo es
correcto.

Cada 12 segundos, se elige un validador para crear un **bloque faro**. Este
faro confirma toda la actividad de transacciones reciente y la hace irreversible.

---

## Por Qué Bigt-ai

| Problema | Cómo lo Soluciona Bigt-ai |
|---------|------------------------------|
| **Transacciones lentas** — Ethereum Capa 1 hace ~30 tx/s, Bitcoin ~7 tx/s | Paralelismo DAG: miles de transacciones por segundo en paralelo |
| **Riesgo de líder único** — si un líder designado falla, la cadena se detiene | El procesamiento de transacciones no tiene cuello de botella de líder único porque los bloques DAG pueden ser creados en paralelo por muchos nodos. Los bloques faro son propuestos por un validador por ranura para proporcionar finalidad. |
| **Finalidad lenta** — Ethereum tarda ~6 minutos en liquidación irreversible | Finalidad Casper FFG en ~3.2 minutos (2 épocas en la mainnet de 8 ranuras); bloques faro confirmados en ~24 segundos |
| **Sin escalado horizontal** — La mayoría de cadenas se ejecutan en un solo libro contable | Múltiples cadenas de aplicación L1, cada una con sus propios validadores y consenso |
| **Vulnerabilidad cuántica** — Las firmas ECDSA pueden ser rotas por computadoras cuánticas | Firmas post-cuánticas ML-DSA-87, con un backstop SLH-DSA opcional |

---

## Arquitectura

Bigt-ai ejecuta dos capas independientes:

```
              Beacon Chain (Security)

Beacon 1 -------- Beacon 2 -------- Beacon 3
     |                |                 |
     | confirms       | confirms        | confirms
     v                v                 v

        Transaction DAG

      A
     / \
    B   C
     \ /
      D
     / \
    E   F
```

- El **DAG** maneja el rendimiento de transacciones. Debido a que muchos bloques pueden
  crearse al mismo tiempo, la red necesita una forma de decidir a qué bloques
  existentes debe conectarse un nuevo bloque. Bigt-ai lo resuelve con la regla
  GHOST ponderada por participación: los bloques nuevos se unen al bloque hijo
  con el mayor peso de participación acumulado, de modo que la rama más pesada
  gana mientras que los caminos alternativos aún pueden crecer.

- La **cadena faro** proporciona finalidad. Cada 12 segundos, un validador
  elegido por un proceso aleatorio imparcial produce un bloque faro que confirma
  la actividad reciente del DAG. Bigt-ai usa el mismo mecanismo de finalidad que
  Ethereum (Casper FFG). Una vez que más de dos tercios del stake efectivo están de acuerdo, los
  bloques confirmados se vuelven permanentes.

Las dos capas son complementarias: el DAG proporciona velocidad y paralelismo;
la cadena faro proporciona seguridad y finalidad.

---

## DAG y Procesamiento en Paralelo

### Cómo funciona el DAG

En una cadena de bloques tradicional, los bloques se crean uno tras otro en una sola
línea. Esto crea un cuello de botella — todos deben esperar al siguiente bloque.

Bigt-ai usa un DAG, donde cada bloque se conecta a dos bloques anteriores
en lugar de uno. Esto permite que múltiples bloques se produzcan simultáneamente:

```
    ┌───┐     ┌───┐     ┌───┐
    │ G │────►│ A │────►│ B │────► ...
    └───┘     └───┘     └───┘
       \         \
        \         └───┐     ┌───┐
         └───┐    │ C │────►│ D │
              │    └───┘     └───┘
              │
              └───┐    ┌───┐
                  │ E │────► ...
                  └───┘
```

Beneficios clave:

- **Múltiples bloques en paralelo** — sin esperar a un solo líder.
- **Los turnos de proponente perdidos no detienen la admisión** — los bloques
  DAG siguen llegando aunque se omita una ranura de faro.
- **Confirmaciones más rápidas** — las transacciones se confirman en segundos, no en
  minutos.

### Cómo funciona la selección de punta

Cuando se crea un nuevo bloque, necesita elegir dos bloques existentes para
conectarse. La elección de bifurcación es LMD-GHOST determinista: el recorrido
sigue al hijo con el mayor peso de atestación acumulado (incluido el peso de sus
descendientes), con desempate determinista por hash, y la segunda punta es la
mejor rama tras excluir la primera. Todos los nodos eligen las mismas puntas a
partir de la misma vista.

### Validación de transacciones

Cada transacción se verifica antes de entrar a la red:

1. **Verificación de formato** — sin entradas duplicadas, sin valores negativos.
2. **Verificación de firma** — la firma del remitente se verifica
   inmediatamente.
3. **Prevención de doble gasto** — los mismos fondos no pueden gastarse dos veces en
   la cola pendiente.
4. **Verificación de comisión** — cada transacción debe incluir una comisión mínima.

Las transacciones inválidas se rechazan al momento de envío, no cuando se produce un
bloque.

---

## Prueba de Participación y Finalidad

### Cómo se eligen los validadores

Cada 12 segundos, un validador es seleccionado para producir un bloque faro. La
semilla de selección se deriva del último checkpoint finalizado, de modo que
cada nodo deriva el mismo proponente y ningún participante individual puede
sesgar la elección.

Los validadores se registran depositando al menos 32,000 BIG
(32,000,000,000 unidades base). Pueden ser
penalizados si se comportan incorrectamente (ej., firmando bloques conflictivos). Las penalizaciones
incluyen la pérdida de fondos apostados.

### Cómo funciona la finalidad

Al final de cada época (en mainnet cada 8 ranuras, aproximadamente 1.6 minutos),
la red evalúa qué bloques han recibido suficiente apoyo de validadores:

- Un checkpoint se **justifica** cuando más de dos tercios del stake efectivo
  total atestigua su enlace source→target.
- Un checkpoint se **finaliza** cuando un checkpoint justificado posterior
  enlaza de vuelta a él (regla de dos épocas de Casper FFG); se finaliza la
  fuente de un enlace de supermayoría, no el objetivo de inmediato.
- Una vez finalizado, un bloque nunca puede revertirse (a menos que un tercio de todos los
  validadores apostados conspire para hacerlo).

### Pool de comisiones y recompensas a validadores

El sistema tiene **inflación cero** — no se acuñan nuevos tokens como subsidios de
bloque. La oferta total de BIG es fija en el génesis y nunca aumenta.

En las cadenas con comisiones, cada transacción paga una comisión. Las comisiones
se acumulan durante cada época y se distribuyen al límite de la época entre los
validadores que atestiguaron, de forma proporcional a su stake efectivo
(limitado). El stake efectivo está limitado a un bono mínimo (32,000 BIG), por lo
que apostar más no aumenta el peso ni la recompensa. Todo el pool de recompensas
proviene del uso de la red, no de la expansión monetaria.

---

## Arquitectura Multicapa

### Una Capa 0, muchas cadenas Capa 1

Hay **exactamente una cadena Capa 0 en todo el mundo**. Es la cadena de liquidación
donde se crea el token nativo (BIG) y se ancla todo el valor entre cadenas. Los
tokens personalizados se emiten en la L1 que los aloja (actualmente la cadena
order-match); la Capa 0 solo transporta BIG y valor wrapped/bridged.

Puede haber **muchas cadenas Capa 1**, cada una ejecutándose independientemente con sus propios
validadores, base de datos y consenso:

```
                    Layer 0 (settlement)
                           │
            ┌───────────────┼───────────────┐
            │               │               │
       L1-order        L1-contract       L1-payment
     (order match)    (smart contract)  (transfers only)
            │               │               │
       L1-social        (more L1s...)
     (social payments)
```

Cada cadena L1:
- Tiene sus propios validadores y consenso.
- Recibe BIG mediante el puente de la bóveda desde L0 (sin acuñación nativa), salvo un carryover de génesis/arranque CSV explícito.
- Está completamente aislada — una falla en una L1 no afecta a otras.
- Usa su propio `chainId` para evitar que bloques de una cadena sean aceptados por
  otra.

### Escalabilidad horizontal

Debido a que cada cadena L1 está completamente aislada y el ID de cadena es configurable,
puede ejecutar múltiples instancias del mismo tipo:

```
CHAIN_ID=PAYMENT-US  →  payment chain for US region
CHAIN_ID=PAYMENT-EU  →  payment chain for EU region
```

Cada instancia busca un rendimiento comparable al de L0, por lo que la capacidad
total crece con el número de instancias L1. El valor entre cadenas sigue
requiriendo un anclaje y finalidad en L0, así que las cadenas no son
completamente independientes para la liquidación.

### Tipos de cadena disponibles

| Cadena | Propósito |
|-------|-----------|
| Liquidación L0 | Acuñación de BIG, liquidación, anclajes globales |
| Emparejamiento de órdenes L1 | Emparejamiento descentralizado de libro de órdenes |
| Contrato inteligente L1 | Ejecución de contratos de propósito general |
| Social L1 | Pagos sociales |
| Pago L1 | Solo transferencias (superficie de ataque mínima) |

---

## Seguridad Post-Cuántica

Las entradas post-cuánticas se firman con ML-DSA-87 (estándar final aprobado
por NIST). Las entradas EC heredadas siguen siendo válidas y pueden migrarse.
ML-DSA-87 es el
esquema obligatorio. Una firma SLH-DSA-SHA2-256s se verifica siempre que una
clave o firma la incluya, pero nunca es obligatoria: no existe una altura de
activación (ver `docs/technical.md`):

| Algoritmo | Estándar | Nivel de Seguridad |
|-----------|----------|---------------|
| ML-DSA-87 (Dilithium) | FIPS 204 | Categoría 5 |
| SLH-DSA-SHA2-256s (SPHINCS+) | FIPS 205 | Categoría 5 |

En el modo dual opcional, los dos algoritmos se basan en supuestos matemáticamente independientes (criptografía
de retículos y funciones hash). Romper uno no rompe el otro. Un
atacante necesitaría romper ambos simultáneamente para falsificar una sola
transacción.

Una frase semilla BIP39 estándar genera determinísticamente ambos pares de claves.
Si algún algoritmo llegara a romperse, el sistema soporta la actualización a un
reemplazo sin cambiar el formato de transacción ni invalidar fondos
existentes.

---

## Rendimiento medido

Estos son los mejores resultados medidos en `docs/performance.md`, no objetivos.
Las ejecuciones de un solo nodo usaron PostgreSQL 16 y el harness local
(`helper/fulltest/benchmarklocal.sh` / `ConfirmedPaymentBenchmark`) y
confirmaron todas las transacciones enviadas. Las ejecuciones en malla usaron
`MeshBench` por HTTP y están limitadas por la admisión en el mempool.

| Configuración | Carga ofrecida | Tasa de envío | Tasa confirmada |
| --- | --- | --- | --- |
| Un nodo, host de 8 núcleos | 200.000 tx, slots de 1 s | 1.626 tx/s | 1.094,8 tx/s |
| **Un nodo, Aliyun `g8i.16xlarge` (64 vCPU)** | **200.000 tx, slots de 1 s** | **13.880 tx/s** | **2.756,5 tx/s** |
| Un nodo, 8 núcleos, ajustado | 60.000–100.000 tx, 500 tx/bloque, slots de 4 s | 1.511 tx/s | **726,8 tx/s sostenidas** (pico de 749,6 tx/s) |
| Malla multi-nodo, 1/3/5 nodos | Carga HTTP con `MeshBench` | 400–650 tx/s ofrecidas | ~500 tx/s de pico confirmado |
| **Malla de 100 nodos, hosts de 8 núcleos** (estimación, escalada de las pruebas de 1/3/5 nodos) | 500 tx/bloque, ranuras de 4 s | ~1.500 tx/s ofrecidas | **~500 tx/s sostenidas** (~600 tx/s de pico) |

Qué muestran las cifras:

- **La confirmación es a ráfagas.** El primer beacon tras el ensamblaje puede
  absorber todo el conjunto de referencias pendiente en un solo connect; se
  observaron ráfagas de ~1.587 tx/s. El rendimiento sostenido depende de
  mantener pequeño el volumen por beacon, por eso la configuración ajustada usa
  ~500 tx/bloque.
- **Más nodos aportan resiliencia, no throughput por slot.** Las mallas de 1, 3
  y 5 nodos confirmaron a ~500 tx/s; añadir réplicas no acelera el consenso.
- **100 nodos en hosts de 8 núcleos se quedan en esa banda (estimación).** Como
  la capacidad de confirmación es casi constante respecto al número de nodos,
  una malla de 100 nodos debería confirmar ~450–600 tx/s sostenidas (~600 tx/s
  de pico), con el techo de ~727 tx/s del nodo único de 8 núcleos ajustado como
  cota superior cuando cada nodo usa su propia base de datos. Lo que crece con
  100 nodos es el coste de retransmisión, no la CPU: un bloque de 500 tx ocupa
  ~3–4 MB con firmas ML-DSA-87 (~4,6 KB por transacción), así que con ranuras
  de 4 s cada nodo retransmite ~1 MB por enlace y segundo, y el tráfico
  agregado del clúster escala con el fan-out de pares.
- **PostgreSQL no fue el cuello de botella** en estas ejecuciones (pico ~26 %
  de CPU); lo fueron la CPU del host y el coste de connect por beacon.
- Las cifras dependen del tamaño del host, la cadencia de slots, la profundidad
  del backlog y el estado de la base de datos. Recrear la base de datos entre
  campañas; una base compartida con una tabla `outputs` grande y autovacuum
  retrasado puede reducir el resultado a la mitad.

## Comparación

| Métrica | Bigt-ai | Ethereum L1 | Visa |
|--------|-----------|--------|-------------|
| Libro contable | DAG + cadena faro | Cadena única | Centralizado |
| Consenso | GHOST + Casper FFG | Gasper | Autoridad |
| Tiempo de ranura | 12s | 12s | — |
| Finalidad | ~3.2 min** | ~6.4 min | Instantánea |
| Pico de envío tx/s | 13.880 medidos en 64 vCPU (~1.500 por nodo de 8 núcleos) | ~30 | 24.000 |
| Pico confirmadas tx/s | 2.756,5 medidos en 64 vCPU; ~727 estables en 8 núcleos; ~500 en una malla de 100 nodos de 8 núcleos (estimación) | ~15–30 | ~1.700 |
| Ejecución en paralelo | Nativo DAG | EVM secuencial | BD fragmentada |

\*\*Finalidad Casper FFG (2 épocas). Confirmación de bloque faro ~24s (2 ranuras).

### Ventajas clave

- **Sin cuello de botella de líder único** — los bloques de transacciones pueden ser creados por
  cualquier nodo. Los proponentes de bloques faro proporcionan finalidad sin limitar el
  rendimiento.
- **Escalado horizontal** — cadenas L1 adicionales aumentan la capacidad sin
  cambios de protocolo.
- **Modelo UTXO** — las transacciones son inherentemente paralelas porque
  referencian entradas distintas.
- **Seguridad post-cuántica** — firmas ML-DSA-87 desde el lanzamiento, con suite dual SLH-DSA opcional.

---

## Conclusión

Bigt-ai combina un DAG paralelo para alto rendimiento con una cadena faro
de Prueba de Participación para finalidad determinista. Esta arquitectura elimina el
cuello de botella de líder único encontrado en las cadenas de bloques tradicionales mientras preserva
fuertes garantías de seguridad.

La Capa 0 proporciona liquidación global. Las cadenas Capa 1 independientes permiten el
escalado horizontal a través de aplicaciones especializadas sin sobrecarga de coordinación
entre cadenas.

En conjunto, estas decisiones de diseño ofrecen alto rendimiento de transacciones, confirmación
rápida, escalabilidad modular, suministro fijo de tokens y seguridad post-cuántica
dentro de una arquitectura unificada.

---

## Apéndice: Guía del Desarrollador

### Configuración de nodo

| Módulo | Puerto | BD predeterminada | Rol |
|--------|------|------------|------|
| `layer0-server` | 8081 | `info_l0` | Nodo completo L0 |
| `l1-order-server` | 8083 | `info_order` | Emparejamiento de órdenes L1 |
| `l1-payment-server` | 8091 | `info_payment` | Pago L1 |

### Variables de entorno

| Variable | Predeterminado | Descripción |
|----------|---------|-------------|
| `CHAIN_ID` | (varía) | Identificador de cadena L1 |
| `FEE_DEFAULT` | 1000 | Comisión mínima de transacción (BIG) |
| `POS_SLOT_INTERVAL_MS` | 12000 | Duración de ranura en ms |
| `slotsPerEpoch` | 8 | Ranuras por época (parámetro de consenso, sin clave -D) |

### Alcance de tipos de bloque por cadena

| Cadena | Tipos de bloque aceptados |
|-------|-------------------------|
| L0 | INITIAL, TRANSFER, BEACON, CROSSTANGLE, STAKE, SLASHING, EXIT |
| L1 order match | INITIAL, TRANSFER, BEACON, CROSSTANGLE, TOKEN_CREATION, ORDER_OPEN, ORDER_CANCEL, STAKE, SLASHING, EXIT, STABLECOIN_POLICY, SECURITY_ACTION, SECURITY_CLAIM, CONTRACT_EVENT, CONTRACTEVENT_CANCEL |
| L1 contract | INITIAL, TRANSFER, BEACON, CROSSTANGLE, CONTRACT_EVENT, CONTRACTEVENT_CANCEL, STAKE, SLASHING, EXIT |
| L1 social | INITIAL, TRANSFER, BEACON, CROSSTANGLE, STAKE, SLASHING, EXIT |
| L1 payment | INITIAL, TRANSFER, BEACON, CROSSTANGLE, STAKE, SLASHING, EXIT |

### Cálculo de recompensas

En cada límite de época, las comisiones acumuladas se distribuyen:

```
For each attesting validator:
  reward = effective_stake × pool / sum_effective_stake
  (effective_stake = min(stake, 32,000 BIG))
```

### Acumulación de comisiones por bloque

```
For each transaction in block:
  surplus = sum_of_BIG_inputs − sum_of_BIG_outputs
  if surplus > 0:
    add surplus to accumulated_fee_pool
```

### Derivación de claves post-cuánticas

Una frase semilla BIP39 de 24 palabras (entropía de 256 bits) genera determinísticamente
ambos pares de claves post-cuánticas mediante HKDF-SHA256. Los primeros 32 bytes siembran
ML-DSA-87, los segundos 32 bytes siembran SLH-DSA-SHA2-256s.

### Presupuesto de tamaño de bloque (firmas post-cuánticas)

| Componente | Tamaño |
|-----------|--------|
| Firma ML-DSA-87 | 4.6 KB |
| Firma SLH-DSA-256s | 16 KB |
| Total por entrada | ~23 KB |
| 100 tx/bloque | ~3 MB (factible) |
| 500 tx/bloque | ~12 MB (factible) |
| 2,000 tx/bloque | ~48 MB (necesita límite de 100 MB) |
