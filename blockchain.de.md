# Bigt-ai: Eine skalierbare Multi-Layer-Blockchain

## Wie Bigt-ai funktioniert

Bigt-ai kombiniert zwei Technologien:

- Ein **DAG (Directed Acyclic Graph)**, der viele Transaktionen gleichzeitig
  verarbeiten kann für hohe Geschwindigkeit.
- Eine **Proof-of-Stake (PoS) Beacon Chain**, die diese Transaktionen periodisch
  bestätigt und dauerhaft macht.

Stellen Sie sich den DAG als eine Autobahn vor, die den Verkehr schnell
bewegt, während die Beacon Chain als Verkehrsbehörde fungiert, die periodisch
bestätigt, dass alles korrekt ist.

Alle 12 Sekunden wird ein Validator ausgewählt, um einen **Beacon-Block** zu
erstellen. Dieser Beacon bestätigt alle aktuellen Transaktionsaktivitäten und
macht sie unumkehrbar.

---

## Warum Bigt-ai

| Problem | Wie Bigt-ai es löst |
|---------|------------------------|
| **Langsame Transaktionen** — Ethereum Layer 1 schafft ~30 Tx/s, Bitcoin ~7 Tx/s | DAG-Parallelität: Tausende von Transaktionen pro Sekunde parallel |
| **Single-Leader-Risiko** — wenn ein designierter Leader ausfällt, bleibt die Chain stecken | Die Transaktionsverarbeitung hat keinen Single-Leader-Engpass, da DAG-Blöcke von vielen Knoten parallel erstellt werden können. Beacon-Blöcke werden von einem Validator pro Slot vorgeschlagen, um Finalität zu gewährleisten. |
| **Langsame Finalität** — Ethereum braucht ~6 Minuten für irreversible Abwicklung | Casper FFG-Finalität in ~3,2 Minuten (2 Epochen auf dem 8-Slot-Mainnet); Beacon-Blöcke werden in ~24 Sekunden bestätigt |
| **Keine horizontale Skalierung** — Die meisten Chains laufen auf einem einzigen Ledger | Viele L1-Anwendungschains, jede mit eigenen Validatoren und eigenem Konsens |
| **Quanten-Verwundbarkeit** — ECDSA-Signaturen können von Quantencomputern geknackt werden | Post-Quanten-ML-DSA-87-Signaturen mit optionalem SLH-DSA-Backstop |

---

## Architektur

Bigt-ai betreibt zwei unabhängige Layer:

```
              Beacon Chain (Sicherheit)

Beacon 1 -------- Beacon 2 -------- Beacon 3
     |                |                 |
     | bestätigt      | bestätigt       | bestätigt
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

- Der **DAG** bewältigt den Transaktionsdurchsatz. Da viele Blöcke gleichzeitig
  erstellt werden können, benötigt das Netzwerk eine Möglichkeit zu entscheiden,
  mit welchen bestehenden Blöcken ein neuer Block verbunden werden soll. Bigt-ai
  löst dies mit der stake-gewichteten GHOST-Regel: Neue Blöcke hängen sich an
  den Kind-Block mit dem größten akkumulierten Stake-Gewicht, sodass der
  schwerste Zweig gewinnt, während alternative Pfade weiter wachsen können.

- Die **Beacon Chain** sorgt für Finalität. Alle 12 Sekunden erzeugt ein Validator,
  der durch einen unvoreingenommenen Zufallsprozess ausgewählt wird, einen
  Beacon-Block, der die aktuellen DAG-Aktivitäten bestätigt. Bigt-ai verwendet
  denselben Finalitätsmechanismus wie Ethereum (Casper FFG). Sobald mehr als zwei Drittel
  des effektiven Stakes zustimmen, werden die bestätigten Blöcke dauerhaft.

Die beiden Layer ergänzen sich: Der DAG bietet Geschwindigkeit und Parallelität;
die Beacon Chain bietet Sicherheit und Finalität.

---

## DAG und Parallelverarbeitung

### Wie der DAG funktioniert

In einer traditionellen Blockchain werden Blöcke nacheinander in einer einzigen
Linie erstellt. Dies erzeugt einen Engpass — jeder muss auf den nächsten Block
warten.

Bigt-ai verwendet einen DAG, bei dem jeder Block mit zwei vorherigen Blöcken
statt einem verbunden wird. Dies ermöglicht die gleichzeitige Erstellung mehrerer
Blöcke:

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

Wichtige Vorteile:

- **Mehrere Blöcke parallel** — kein Warten auf einen einzelnen Leader.
- **Verpasste Proposer-Runden stoppen die Aufnahme nicht** — DAG-Blöcke
  kommen weiter an, auch wenn ein Beacon-Slot übersprungen wird.
- **Schnellere Bestätigungen** — Transaktionen werden in Sekunden bestätigt,
  nicht in Minuten.

### Wie die Tip-Auswahl funktioniert

Wenn ein neuer Block erstellt wird, muss er zwei bestehende Blöcke auswählen,
mit denen er verbunden wird. Die Fork-Choice ist deterministisches LMD-GHOST:
Der Walk folgt dem Kind mit dem größten akkumulierten Attestation-Gewicht
(einschließlich des Gewichts seiner Nachfahren), mit deterministischem
Hash-Tie-Break; die zweite Spitze ist der beste Zweig nach Ausschluss der
ersten. Jeder Knoten wählt aus derselben Sicht dieselben Spitzen.

### Transaktionsvalidierung

Jede Transaktion wird vor dem Eintritt in das Netzwerk geprüft:

1. **Formalprüfung** — keine doppelten Eingaben, keine negativen Werte.
2. **Signaturprüfung** — die Signatur des Absenders wird sofort überprüft.
3. **Double-Spend-Prävention** — dieselben Mittel können in der Warteschlange
   nicht zweimal ausgegeben werden.
4. **Gebührenprüfung** — jede Transaktion muss eine Mindestgebühr enthalten.

Ungültige Transaktionen werden bereits bei der Einreichung abgelehnt, nicht erst
bei der Blockproduktion.

---

## Proof of Stake und Finalität

### Wie Validatoren ausgewählt werden

Alle 12 Sekunden wird ein Validator ausgewählt, um einen Beacon-Block zu
erstellen. Der Auswahl-Seed stammt vom zuletzt finalisierten Checkpoint, sodass
jeder Knoten denselben Proposer ableitet und kein einzelner Teilnehmer die Wahl
beeinflussen kann.

Validatoren registrieren sich, indem sie mindestens 32.000 BIG (32.000.000.000
Basiseinheiten) hinterlegen.
Sie können bestraft werden, wenn sie sich falsch verhalten (z. B. durch Signieren
widersprüchlicher Blöcke). Zu den Strafen gehört der Verlust der eingesetzten
Mittel.

### Wie Finalität funktioniert

Am Ende jeder Epoche (auf Mainnet alle 8 Slots, etwa 1,6 Minuten) bewertet das Netzwerk,
welche Blöcke genügend Validator-Unterstützung erhalten haben:

- Ein Checkpoint wird **gerechtfertigt (justified)**, wenn mehr als zwei
  Drittel des gesamten effektiven Stakes den source→target-Link bezeugen.
- Ein Checkpoint wird **finalisiert (finalized)**, wenn ein späterer
  gerechtfertigter Checkpoint zurück auf ihn verweist (Casper-FFG-Zwei-Epochen-
  Regel); finalisiert wird die Quelle eines Supermajority-Links, nicht sofort das
  Ziel.
- Einmal finalisiert, kann ein Block nie rückgängig gemacht werden (es sei denn,
  ein Drittel aller eingesetzten Validatoren verschwört sich, dies zu tun).

### Gebührenpool und Validator-Belohnungen

Das System hat **keine Inflation** — es werden keine neuen Token als
Block-Subventionen geprägt. Das gesamte Angebot an BIG ist bei der Genesis
festgelegt und erhöht sich nie.

Auf gebührenpflichtigen Chains zahlt jede Transaktion eine Gebühr. Gebühren
sammeln sich während jeder Epoche an und werden an der Epochengrenze an die
Validatoren verteilt, die attestiert haben, anteilig zu ihrem effektiven
(gedeckelten) Stake. Der effektive Stake ist auf eine Mindestanlage (32.000 BIG)
begrenzt; mehr Einsatz erhöht weder Gewicht noch Belohnung. Der gesamte
Belohnungspool stammt aus der Netzwerknutzung, nicht aus Geldmengenausweitung.

---

## Multi-Layer-Architektur

### Ein Layer 0, viele Layer 1 Chains

Es gibt **weltweit genau eine Layer 0 Chain**. Sie ist die Abwicklungskette
(Settlement Chain), auf der der native Token (BIG) erzeugt und alle ketten-
übergreifenden Werte verankert werden. Benutzerdefinierte Token werden auf der
L1 ausgegeben, die sie hostet (derzeit die Order-Match-Chain); L0 trägt nur BIG
und wrapped/bridged Value.

Es kann **viele Layer 1 Chains** geben, die jeweils unabhängig mit eigenen
Validatoren, eigener Datenbank und eigenem Konsens laufen:

```
                    Layer 0 (Settlement)
                           │
            ┌───────────────┼───────────────┐
            │               │               │
       L1-Order         L1-Contract       L1-Payment
     (Order-Matching)  (Smart Contract)  (nur Transfers)
            │               │               │
       L1-Social        (weitere L1s...)
     (Social Payments)
```

Jede L1 Chain:
- Hat ihre eigenen Validatoren und ihren eigenen Konsens.
- Erhält BIG über die Vault-Brücke von L0 (kein natives Minting), außer bei explizitem Genesis-Carryover/CSV-Bootstrap.
- Ist vollständig isoliert — ein Fehler auf einer L1 beeinträchtigt keine
  anderen.
- Verwendet ihre eigene `chainId`, um zu verhindern, dass Blöcke einer Chain von
  einer anderen akzeptiert werden.

### Horizontale Skalierbarkeit

Da jede L1 Chain vollständig isoliert und die Chain-ID konfigurierbar ist,
können Sie mehrere Instanzen desselben Typs betreiben:

```
CHAIN_ID=PAYMENT-US  →  Payment-Chain für die US-Region
CHAIN_ID=PAYMENT-EU  →  Payment-Chain für die EU-Region
```

Jede Instanz strebt einen vergleichbaren Durchsatz wie L0 an, sodass die
Gesamtkapazität mit der Anzahl der L1-Instanzen wächst. Kettenübergreifender
Wert benötigt weiterhin einen L0-Anker und L0-Finalität; für die Abwicklung sind
die Chains daher nicht vollständig unabhängig.

### Verfügbare Chain-Typen

| Chain | Zweck |
|-------|---------|
| L0 Settlement | BIG-Minting, Settlement, globale Anker |
| L1 Order Match | Dezentrales Orderbuch-Matching |
| L1 Smart Contract | Allgemeine Vertragsausführung |
| L1 Social | Soziale Zahlungen |
| L1 Payment | Nur Transfers (minimale Angriffsfläche) |

---

## Post-Quanten-Sicherheit

Post-Quanten-Eingänge werden mit ML-DSA-87 signiert (NIST-zugelassener
Endstandard). Legacy-EC-Eingänge bleiben gültig und können migriert werden. ML-DSA-87 ist das
verbindliche Verfahren. Eine SLH-DSA-SHA2-256s-Signatur wird geprüft, sobald
ein Schlüssel oder eine Signatur sie enthält, ist aber nie vorgeschrieben —
eine Aktivierungshöhe gibt es nicht (siehe `docs/technical.md`):

| Algorithmus | Standard | Sicherheitsstufe |
|-----------|----------|---------------|
| ML-DSA-87 (Dilithium) | FIPS 204 | Kategorie 5 |
| SLH-DSA-SHA2-256s (SPHINCS+) | FIPS 205 | Kategorie 5 |

Im optionalen Dual-Suite-Modus beruhen die beiden Algorithmen auf mathematisch unabhängigen Annahmen
(Gitterkryptographie und Hash-Funktionen). Das Brechen des einen bricht nicht
den anderen. Ein Angreifer müsste beide gleichzeitig brechen, um eine einzige
Transaktion zu fälschen.

Ein standardmäßiger BIP39-Seed-Satz generiert deterministisch beide
Schlüsselpaare. Sollte ein Algorithmus jemals gebrochen werden, unterstützt das
System ein Upgrade auf einen Ersatz, ohne das Transaktionsformat zu ändern oder
vorhandene Guthaben ungültig zu machen.

---

## Gemessene Leistung

Dies sind die besten gemessenen Ergebnisse aus `docs/performance.md`, keine
Ziele. Einzelknoten-Läufe nutzten PostgreSQL 16 und den lokalen Harness
(`helper/fulltest/benchmarklocal.sh` / `ConfirmedPaymentBenchmark`) und
bestätigten jede eingereichte Transaktion. Mesh-Läufe nutzten `MeshBench` über
HTTP und sind durch die Mempool-Aufnahme begrenzt.

| Aufbau | Angebotene Last | Einreichrate | Bestätigte Rate |
| --- | --- | --- | --- |
| Einzelknoten, 8-Kern-Host | 200.000 Tx, 1-s-Slots | 1.626 Tx/s | 1.094,8 Tx/s |
| **Einzelknoten, Aliyun `g8i.16xlarge` (64 vCPU)** | **200.000 Tx, 1-s-Slots** | **13.880 Tx/s** | **2.756,5 Tx/s** |
| Einzelknoten, 8 Kerne, getunt | 60.000–100.000 Tx, 500 Tx/Block, 4-s-Slots | 1.511 Tx/s | **726,8 Tx/s dauerhaft** (749,6 Tx/s Spitze) |
| Multi-Node-Mesh, 1/3/5 Knoten | HTTP-Last über `MeshBench` | 400–650 Tx/s angeboten | ~500 Tx/s Spitzen-Bestätigungsrate |
| **100-Knoten-Mesh, 8-Kern-Hosts** (Schätzung, aus den 1/3/5-Knoten-Läufen skaliert) | 500 Tx/Block, 4-s-Slots | ~1.500 Tx/s angeboten | **~500 Tx/s dauerhaft** (~600 Tx/s Spitzen-Slope) |

Was die Zahlen zeigen:

- **Bestätigung erfolgt stoßweise.** Das erste Beacon nach der Zusammenstellung
  kann den gesamten ausstehenden Referenzsatz in einem Connect aufnehmen;
  beobachtete Wellen erreichten ~1.587 Tx/s. Dauerhafter Durchsatz hängt davon
  ab, das Connect-Volumen pro Beacon klein zu halten — daher ~500 Tx/Block in
  der getunten Konfiguration.
- **Mehr Knoten bringen Ausfallsicherheit, nicht Slot-Durchsatz.** Das Mesh mit
  1, 3 und 5 Knoten bestätigte jeweils etwa ~500 Tx/s; der Konsens wird durch
  zusätzliche Replikate nicht schneller.
- **100 Knoten auf 8-Kern-Hosts bleiben in diesem Band (Schätzung).** Da die
  Bestätigungskapazität nahezu unabhängig von der Knotenzahl ist, wird ein
  100-Knoten-Mesh voraussichtlich ~450–600 Tx/s dauerhaft bestätigen (~600
  Tx/s Spitzen-Slope); die getunte 8-Kern-Einzelknoten-Obergrenze von ~727
  Tx/s bleibt die Obergrenze, wenn jeder Knoten eine eigene Datenbank betreibt.
  Was mit 100 Knoten wächst, sind die Relay-Kosten, nicht die CPU: Ein Block
  mit 500 Tx ist mit ML-DSA-87-Signaturen (~4,6 KB pro Transaktion) ~3–4 MB
  groß, bei 4-s-Slots leitet also jeder Knoten ~1 MB pro Link und Sekunde
  weiter, und der aggregierte Cluster-Verkehr skaliert mit dem Peer-Fanout.
- **PostgreSQL war in diesen Läufen nicht der Engpass** (Spitze ~26 % CPU);
  Host-CPU und die Connect-Kosten pro Beacon waren es.
- Die Werte hängen stark von Host-Größe, Slot-Kadenz, Backlog-Tiefe und
  Datenbankzustand ab. Die Benchmark-Datenbank zwischen Kampagnen neu anlegen;
  eine geteilte Datenbank mit großer `outputs`-Tabelle und verzögerndem
  Autovacuum kann das Ergebnis halbieren.

## Vergleich

| Metrik | Bigt-ai | Ethereum L1 | Visa |
|--------|-----------|--------|-------------|
| Ledger | DAG + Beacon Chain | Single Chain | Zentralisiert |
| Konsens | GHOST + Casper FFG | Gasper | Autorität |
| Slot-Zeit | 12s | 12s | — |
| Finalität | ~3,2 Min.** | ~6,4 Min. | Sofort |
| Spitzen-Einreichung Tx/s | 13.880 gemessen auf 64 vCPU (~1.500 pro 8-Kern-Knoten) | ~30 | 24.000 |
| Spitzen-Bestätigung Tx/s | 2.756,5 gemessen auf 64 vCPU; ~727 stabil auf 8 Kernen; ~500 in einem 100-Knoten-Mesh aus 8-Kern-Hosts (Schätzung) | ~15–30 | ~1.700 |
| Parallele Ausführung | DAG-nativ | Sequentielles EVM | Sharded DB |

\*\*Casper FFG-Finalität (2 Epochen). Beacon-Block-Bestätigung ~24s (2 Slots).

### Wichtige Vorteile

- **Kein Single-Leader-Engpass** — Transaktionsblöcke können von jedem Knoten
  erstellt werden. Beacon-Block-Ersteller sorgen für Finalität, ohne den
  Durchsatz zu begrenzen.
- **Horizontale Skalierung** — zusätzliche L1 Chains erhöhen die Kapazität ohne
  Protokolländerungen.
- **UTXO-Modell** — Transaktionen sind von Natur aus parallel, da sie
  unterschiedliche Eingaben referenzieren.
- **Post-Quanten-Sicherheit** — ML-DSA-87-Signaturen ab dem Start, optional mit SLH-DSA-Dual-Suite.

---

## Fazit

Bigt-ai kombiniert einen parallelen DAG für hohen Durchsatz mit einer
Proof-of-Stake-Beacon-Chain für deterministische Finalität. Diese Architektur
beseitigt den Single-Leader-Engpass traditioneller Blockchains, während starke
Sicherheitsgarantien erhalten bleiben.

Layer 0 bietet globale Abwicklung. Unabhängige Layer 1 Chains ermöglichen
horizontale Skalierung über spezialisierte Anwendungen hinweg ohne
Chain-übergreifenden Koordinationsaufwand.

Zusammen liefern diese Designentscheidungen einen hohen Transaktionsdurchsatz,
schnelle Bestätigungen, modulare Skalierbarkeit, ein festes Token-Angebot und
Post-Quanten-Sicherheit innerhalb einer einheitlichen Architektur.

---

## Anhang: Entwicklerhandbuch

### Knotenkonfiguration

| Modul | Port | Standard-DB | Rolle |
|--------|------|------------|------|
| `layer0-server` | 8081 | `info_l0` | L0-Vollknoten |
| `l1-order-server` | 8083 | `info_order` | L1-Order-Matching |
| `l1-payment-server` | 8091 | `info_payment` | L1-Zahlungen |

### Umgebungsvariablen

| Variable | Standard | Beschreibung |
|----------|---------|-------------|
| `CHAIN_ID` | (variiert) | L1-Chain-Kennung |
| `FEE_DEFAULT` | 1000 | Minimale Transaktionsgebühr (BIG) |
| `POS_SLOT_INTERVAL_MS` | 12000 | Slot-Dauer in ms |
| `slotsPerEpoch` | 8 | Slots pro Epoche (Konsensparameter, kein -D-Key) |

### Blocktyp-Eingrenzung pro Chain

| Chain | Akzeptierte Blocktypen |
|-------|---------------------|
| L0 | INITIAL, TRANSFER, BEACON, CROSSTANGLE, STAKE, SLASHING, EXIT |
| L1 Order Match | INITIAL, TRANSFER, BEACON, CROSSTANGLE, TOKEN_CREATION, ORDER_OPEN, ORDER_CANCEL, STAKE, SLASHING, EXIT, STABLECOIN_POLICY, SECURITY_ACTION, SECURITY_CLAIM, CONTRACT_EVENT, CONTRACTEVENT_CANCEL |
| L1 Contract | INITIAL, TRANSFER, BEACON, CROSSTANGLE, CONTRACT_EVENT, CONTRACTEVENT_CANCEL, STAKE, SLASHING, EXIT |
| L1 Social | INITIAL, TRANSFER, BEACON, CROSSTANGLE, STAKE, SLASHING, EXIT |
| L1 Payment | INITIAL, TRANSFER, BEACON, CROSSTANGLE, STAKE, SLASHING, EXIT |

### Belohnungsberechnung

An jeder Epochengrenze werden die angesammelten Gebühren verteilt:

```
Für jeden attestierenden Validator:
  belohnung = effektiver_einsatz × pool / summe_effektiver_einsatz
  (effektiver_einsatz = min(einsatz, 32.000 BIG))
```

### Gebührenakkumulation pro Block

```
Für jede Transaktion im Block:
  überschuss = summe_der_BIG_eingaben − summe_der_BIG_ausgaben
  wenn überschuss > 0:
    addiere überschuss zum akkumulierten_gebührenpool
```

### Post-Quanten-Schlüsselableitung

Ein 24-Wort-BIP39-Seed-Satz (256-Bit-Entropie) generiert deterministisch beide
Post-Quanten-Schlüsselpaare über HKDF-SHA256. Die ersten 32 Bytes seeden
ML-DSA-87, die zweiten 32 Bytes seeden SLH-DSA-SHA2-256s.

### Blockgrößenbudget (Post-Quanten-Signaturen)

| Komponente | Größe |
|-----------|------|
| ML-DSA-87-Signatur | 4,6 KB |
| SLH-DSA-256s-Signatur | 16 KB |
| Pro Eingabe gesamt | ~23 KB |
| 100 Tx/Block | ~3 MB (machbar) |
| 500 Tx/Block | ~12 MB (machbar) |
| 2.000 Tx/Block | ~48 MB (benötigt 100 MB Limit) |
