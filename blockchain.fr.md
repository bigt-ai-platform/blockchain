# Bigt-ai : une blockchain multi-couche scalable

## Comment fonctionne Bigt-ai

Bigt-ai combine deux technologies :

- Un **DAG (graphe acyclique orienté)** qui permet à de nombreuses transactions d'être
  traitées simultanément pour une grande rapidité.
- Une **chaîne phare Proof-of-Stake (PoS)** qui confirme périodiquement ces
  transactions et les rend permanentes.

Pensez au DAG comme à une autoroute qui déplace le trafic rapidement, tandis que la chaîne
phare agit comme une autorité de la circulation qui certifie périodiquement que tout est
correct.

Toutes les 12 secondes, un validateur est choisi pour créer un **bloc phare**. Cette
balise confirme toute l'activité récente des transactions et la rend irréversible.

---

## Pourquoi Bigt-ai

| Problème | Comment Bigt-ai le résout |
|----------|-----------------------------|
| **Transactions lentes** — Ethereum Layer 1 fait ~30 tx/s, Bitcoin ~7 tx/s | Parallélisme du DAG : des milliers de transactions par seconde en parallèle |
| **Risque de leader unique** — si un leader désigné échoue, la chaîne s'arrête | Le traitement des transactions n'a pas de goulot d'étranglement de leader unique car les blocs DAG peuvent être créés en parallèle par plusieurs nœuds. Les blocs phares sont proposés par un validateur par slot pour fournir la finalité. |
| **Finalité lente** — Ethereum prend ~6 minutes pour un règlement irréversible | Finalité Casper FFG en ~3,2 minutes (2 époques sur le mainnet à 8 slots) ; blocs phares confirmés en ~24 secondes |
| **Aucun passage à l'échelle horizontal** — La plupart des chaînes fonctionnent sur un seul registre | Plusieurs chaînes d'application L1, chacune avec ses propres validateurs et consensus |
| **Vulnérabilité quantique** — les signatures ECDSA peuvent être brisées par les ordinateurs quantiques | Signatures post-quantiques ML-DSA-87, avec un backstop SLH-DSA optionnel |

---

## Architecture

Bigt-ai exécute deux couches indépendantes :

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

- Le **DAG** gère le débit des transactions. Parce que de nombreux blocs peuvent être
  créés en même temps, le réseau a besoin d'un moyen de décider à quels blocs
  existants un nouveau bloc doit se connecter. Bigt-ai résout cela avec la règle
  GHOST pondérée par l'enjeu : les nouveaux blocs s'attachent au bloc enfant portant
  le plus grand poids d'enjeu accumulé, de sorte que la branche la plus lourde
  gagne tandis que les chemins alternatifs peuvent encore se développer.

- La **chaîne phare** fournit la finalité. Toutes les 12 secondes, un validateur
  choisi par un processus aléatoire impartial produit un bloc phare qui confirme
  l'activité récente du DAG. Bigt-ai utilise le même mécanisme de finalité que
  Ethereum (Casper FFG). Une fois que plus de deux tiers de l'enjeu effectif sont d'accord, les
  blocs confirmés deviennent permanents.

Les deux couches sont complémentaires : le DAG offre rapidité et parallélisme ;
la chaîne phare offre sécurité et finalité.

---

## DAG et traitement parallèle

### Comment fonctionne le DAG

Dans une blockchain traditionnelle, les blocs sont créés les uns après les autres en une seule
ligne. Cela crée un goulot d'étranglement — tout le monde doit attendre le bloc suivant.

Bigt-ai utilise un DAG, où chaque bloc se connecte à deux blocs précédents
au lieu d'un. Cela permet à plusieurs blocs d'être produits simultanément :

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

Avantages clés :

- **Plusieurs blocs en parallèle** — pas d'attente pour un seul leader.
- **Les tours de proposant manqués n'arrêtent pas l'admission** — les blocs
  DAG continuent d'arriver même lorsqu'un slot phare est ignoré.
- **Confirmations plus rapides** — les transactions sont confirmées en secondes, pas en
  minutes.

### Comment fonctionne la sélection des pointes

Lorsqu'un nouveau bloc est créé, il doit choisir deux blocs existants auxquels
se connecter. Le choix de branche est LMD-GHOST déterministe : le parcours suit
l'enfant ayant le plus grand poids d'attestation accumulé (y compris le poids de
ses descendants), avec un départage déterministe par hash ; la seconde pointe
est la meilleure branche après exclusion de la première. Tous les nœuds
choisissent les mêmes pointes à partir de la même vue.

### Validation des transactions

Chaque transaction est vérifiée avant d'entrer dans le réseau :

1. **Vérification du format** — pas d'entrées en double, pas de valeurs négatives.
2. **Vérification de la signature** — la signature de l'expéditeur est vérifiée
   immédiatement.
3. **Prévention de la double dépense** — les mêmes fonds ne peuvent pas être dépensés deux fois dans
   la file d'attente en attente.
4. **Vérification des frais** — chaque transaction doit inclure des frais minimums.

Les transactions invalides sont rejetées au moment de la soumission, pas lorsqu'un bloc est
produit.

---

## Preuve d'enjeu et finalité

### Comment les validateurs sont choisis

Toutes les 12 secondes, un validateur est sélectionné pour produire un bloc
phare. La graine de sélection dérive du dernier checkpoint finalisé, de sorte que
chaque nœud dérive le même proposant et qu'aucun participant isolé ne peut
biaiser le choix.

Les validateurs s'inscrivent en déposant au moins 32 000 BIG
(32 000 000 000 unités de base). Ils peuvent être
pénalisés s'ils se comportent mal (par exemple, en signant des blocs contradictoires). Les pénalités
incluent la perte des fonds mis en jeu.

### Comment fonctionne la finalité

À la fin de chaque époque (sur mainnet tous les 8 slots, environ 1,6 minute),
le réseau évalue quels blocs ont reçu suffisamment de soutien des validateurs :

- Un checkpoint devient **justifié** lorsque plus de deux tiers de l'enjeu
  effectif total atteste son lien source→target.
- Un checkpoint devient **finalisé** lorsqu'un checkpoint justifié ultérieur
  renvoie vers lui (règle des deux époques de Casper FFG) ; c'est la source d'un
  lien de supermajorité qui est finalisée, pas la cible immédiatement.
- Une fois finalisé, un bloc ne peut jamais être réverti (à moins qu'un tiers de tous les
  validateurs en jeu conspire pour le faire).

### Pool de frais et récompenses des validateurs

Le système a **zéro inflation** — aucun nouveau jeton n'est frappé comme
subventions de bloc. L'offre totale de BIG est fixée lors de la genèse et n'augmente jamais.

Sur les chaînes avec frais, chaque transaction paie des frais. Les frais
s'accumulent tout au long de chaque époque et sont distribués à la limite de
l'époque aux validateurs ayant attesté, au prorata de leur enjeu effectif
(plafonné). L'enjeu effectif est plafonné à une caution minimale (32 000 BIG) ;
miser davantage n'augmente ni le poids ni la récompense. Le pool de récompenses
provient de l'utilisation du réseau, pas de l'expansion monétaire.

---

## Architecture multi-couche

### Une couche 0, plusieurs chaînes de couche 1

Il existe **exactement une chaîne de couche 0 dans le monde**. C'est la chaîne de règlement
où le jeton natif (BIG) est créé et où toute valeur inter-chaînes est ancrée.
Les jetons personnalisés sont émis sur la L1 qui les héberge (actuellement la
chaîne order-match) ; la couche 0 ne porte que BIG et la valeur wrapped/bridged.

Il peut y avoir **plusieurs chaînes de couche 1**, chacune fonctionnant indépendamment avec ses propres
validateurs, base de données et consensus :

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

Chaque chaîne L1 :
- A ses propres validateurs et consensus.
- Reçoit BIG via le pont du vault depuis L0 (pas de frappe native), sauf carryover de genèse/bootstrap CSV explicite.
- Est totalement isolée — une défaillance sur une L1 n'affecte pas les autres.
- Utilise son propre `chainId` pour empêcher les blocs d'une chaîne d'être acceptés par
  une autre.

### Passage à l'échelle horizontal

Parce que chaque chaîne L1 est totalement isolée et que l'identifiant de chaîne est configurable,
vous pouvez exécuter plusieurs instances du même type :

```
CHAIN_ID=PAYMENT-US  →  payment chain for US region
CHAIN_ID=PAYMENT-EU  →  payment chain for EU region
```

Chaque instance vise un débit comparable à L0, de sorte que la capacité totale
croît avec le nombre d'instances L1. La valeur inter-chaînes nécessite toujours
un ancrage et une finalité L0 ; les chaînes ne sont donc pas totalement
indépendantes pour le règlement.

### Types de chaînes disponibles

| Chaîne | Objectif |
|--------|----------|
| L0 settlement | Frappe de BIG, règlement, ancres globales |
| L1 order match | Correspondance décentralisée de carnet d'ordres |
| L1 smart contract | Exécution de contrats à usage général |
| L1 social | Paiements sociaux |
| L1 payment | Transfert uniquement (surface d'attaque minimale) |

---

## Sécurité post-quantique

Les entrées post-quantiques sont signées avec ML-DSA-87 (norme finale approuvée
par le NIST). Les entrées EC héritées restent valides et peuvent être migrées.
ML-DSA-87 est le
schéma obligatoire. Une signature SLH-DSA-SHA2-256s est vérifiée dès qu'une clé
ou une signature en contient une, mais elle n'est jamais exigée : il n'existe
pas de hauteur d'activation (voir `docs/technical.md`) :

| Algorithme | Norme | Niveau de sécurité |
|------------|-------|--------------------|
| ML-DSA-87 (Dilithium) | FIPS 204 | Catégorie 5 |
| SLH-DSA-SHA2-256s (SPHINCS+) | FIPS 205 | Catégorie 5 |

En mode dual optionnel, les deux algorithmes reposent sur des hypothèses mathématiquement indépendantes (cryptographie
sur réseaux et fonctions de hachage). Briser l'un ne brise pas l'autre. Un
attaquant devrait briser les deux simultanément pour falsifier une seule
transaction.

Une phrase de départ BIP39 standard génère déterministiquement les deux paires de clés.
Si un algorithme est un jour brisé, le système prend en charge la mise à niveau vers un
remplacement sans changer le format de transaction ni invalider les
fonds existants.

---

## Performance mesurée

Voici les meilleurs résultats mesurés dans `docs/performance.md`, pas des
objectifs. Les exécutions mono-nœud ont utilisé PostgreSQL 16 et le harness local
(`helper/fulltest/benchmarklocal.sh` / `ConfirmedPaymentBenchmark`) et ont
confirmé toutes les transactions soumises. Les exécutions en maillage ont utilisé
`MeshBench` via HTTP et sont limitées par l'admission au mempool.

| Configuration | Charge offerte | Débit de soumission | Débit confirmé |
| --- | --- | --- | --- |
| Mono-nœud, hôte 8 cœurs | 200 000 tx, slots de 1 s | 1 626 tx/s | 1 094,8 tx/s |
| **Mono-nœud, Aliyun `g8i.16xlarge` (64 vCPU)** | **200 000 tx, slots de 1 s** | **13 880 tx/s** | **2 756,5 tx/s** |
| Mono-nœud, 8 cœurs, réglé | 60 000–100 000 tx, 500 tx/bloc, slots de 4 s | 1 511 tx/s | **726,8 tx/s durables** (pic à 749,6 tx/s) |
| Maillage multi-nœuds, 1/3/5 nœuds | Charge HTTP via `MeshBench` | 400–650 tx/s offertes | ~500 tx/s de pic confirmé |
| **Maillage de 100 nœuds, hôtes 8 cœurs** (estimation, extrapolée des essais 1/3/5 nœuds) | 500 tx/bloc, slots de 4 s | ~1 500 tx/s offertes | **~500 tx/s durables** (~600 tx/s de pic) |

Ce que montrent les chiffres :

- **La confirmation est en rafales.** Le premier beacon après l'assemblage peut
  absorber tout l'ensemble de références en attente en un seul connect ; des
  rafales de ~1 587 tx/s ont été observées. Le débit durable dépend du maintien
  d'un volume par beacon faible, d'où ~500 tx/bloc dans la configuration réglée.
- **Plus de nœuds apportent de la résilience, pas du débit par slot.** Les
  maillages à 1, 3 et 5 nœuds confirment à ~500 tx/s ; ajouter des répliques
  n'accélère pas le consensus.
- **100 nœuds sur des hôtes 8 cœurs restent dans cette fourchette
  (estimation).** La capacité de confirmation étant quasi constante en nombre
  de nœuds, un maillage de 100 nœuds devrait confirmer ~450–600 tx/s durables
  (~600 tx/s de pic), le plafond réglé de ~727 tx/s du nœud unique 8 cœurs
  restant la borne haute lorsque chaque nœud utilise sa propre base. Ce qui
  croît avec 100 nœuds, c'est le coût de relais, pas le CPU : un bloc de
  500 tx pèse ~3–4 Mo avec des signatures ML-DSA-87 (~4,6 Ko par transaction),
  donc à 4 s par slot chaque nœud relaie ~1 Mo par lien et par seconde, et le
  trafic agrégé du cluster croît avec le fan-out des pairs.
- **PostgreSQL n'était pas le goulot d'étranglement** dans ces exécutions (pic
  ~26 % CPU) ; le CPU de l'hôte et le coût du connect par beacon l'étaient.
- Les chiffres dépendent de la taille de l'hôte, de la cadence des slots, de la
  profondeur du backlog et de l'état de la base. Recréer la base entre les
  campagnes ; une base partagée avec une grande table `outputs` et un autovacuum
  en retard peut diviser le résultat par deux.

## Comparaison

| Métrique | Bigt-ai | Ethereum L1 | Visa |
|----------|-----------|--------|-------------|
| Registre | DAG + beacon chain | Single chain | Centralisé |
| Consensus | GHOST + Casper FFG | Gasper | Autorité |
| Temps de slot | 12s | 12s | — |
| Finalité | ~3,2 min\*\* | ~6,4 min | Instantané |
| Tx/s d'envoi de pointe | 13 880 mesurés sur 64 vCPU (~1 500 par nœud 8 cœurs) | ~30 | 24 000 |
| Tx/s confirmées de pointe | 2 756,5 mesurés sur 64 vCPU ; ~727 stables sur 8 cœurs ; ~500 sur un maillage de 100 nœuds 8 cœurs (estimation) | ~15–30 | ~1 700 |
| Exécution parallèle | DAG-natif | EVM séquentiel | DB fragmentée |

\*\*Finalité Casper FFG (2 époques). Confirmation du bloc phare ~24s (2 slots).

### Avantages clés

- **Pas de goulot d'étranglement de leader unique** — les blocs de transactions peuvent être créés par
  n'importe quel nœud. Les proposants de blocs phares fournissent la finalité sans limiter
  le débit.
- **Passage à l'échelle horizontal** — des chaînes L1 supplémentaires augmentent la capacité sans
  changements de protocole.
- **Modèle UTXO** — les transactions sont intrinsèquement parallèles car elles
  référencent des entrées distinctes.
- **Sécurité post-quantique** — signatures ML-DSA-87 dès le lancement, avec suite duale SLH-DSA optionnelle.

---

## Conclusion

Bigt-ai combine un DAG parallèle pour un débit élevé avec une chaîne
phare Proof-of-Stake pour une finalité déterministe. Cette architecture supprime le
goulot d'étranglement de leader unique présent dans les blockchains traditionnelles tout en préservant
de fortes garanties de sécurité.

La couche 0 fournit un règlement global. Les chaînes de couche 1 indépendantes permettent un
passage à l'échelle horizontal entre des applications spécialisées sans frais de coordination
inter-chaînes.

Ensemble, ces choix de conception offrent un débit de transactions élevé, une confirmation
rapide, une évolutivité modulaire, une offre de jetons fixe et une sécurité
post-quantique dans une architecture unifiée.

---

## Annexe : Guide du développeur

### Configuration des nœuds

| Module | Port | DB par défaut | Rôle |
|--------|------|---------------|------|
| `layer0-server` | 8081 | `info_l0` | Nœud complet L0 |
| `l1-order-server` | 8083 | `info_order` | Correspondance d'ordres L1 |
| `l1-payment-server` | 8091 | `info_payment` | Paiement L1 |

### Variables d'environnement

| Variable | Défaut | Description |
|----------|--------|-------------|
| `CHAIN_ID` | (varie) | Identifiant de chaîne L1 |
| `FEE_DEFAULT` | 1000 | Frais de transaction minimum (BIG) |
| `POS_SLOT_INTERVAL_MS` | 12000 | Durée du slot en ms |
| `slotsPerEpoch` | 8 | Slots par époque (paramètre de consensus, pas de clé -D) |

### Portée des types de blocs par chaîne

| Chaîne | Types de blocs acceptés |
|--------|------------------------|
| L0 | INITIAL, TRANSFER, BEACON, CROSSTANGLE, STAKE, SLASHING, EXIT |
| L1 order match | INITIAL, TRANSFER, BEACON, CROSSTANGLE, TOKEN_CREATION, ORDER_OPEN, ORDER_CANCEL, STAKE, SLASHING, EXIT, STABLECOIN_POLICY, SECURITY_ACTION, SECURITY_CLAIM, CONTRACT_EVENT, CONTRACTEVENT_CANCEL |
| L1 contract | INITIAL, TRANSFER, BEACON, CROSSTANGLE, CONTRACT_EVENT, CONTRACTEVENT_CANCEL, STAKE, SLASHING, EXIT |
| L1 social | INITIAL, TRANSFER, BEACON, CROSSTANGLE, STAKE, SLASHING, EXIT |
| L1 payment | INITIAL, TRANSFER, BEACON, CROSSTANGLE, STAKE, SLASHING, EXIT |

### Calcul des récompenses

À chaque limite d'époque, les frais accumulés sont distribués :

```
For each attesting validator:
  reward = effective_stake × pool / sum_effective_stake
  (effective_stake = min(stake, 32,000 BIG))
```

### Accumulation des frais par bloc

```
For each transaction in block:
  surplus = sum_of_BIG_inputs − sum_of_BIG_outputs
  if surplus > 0:
    add surplus to accumulated_fee_pool
```

### Dérivation des clés post-quantique

Une phrase de départ BIP39 de 24 mots (entropie 256 bits) génère déterministiquement
les deux paires de clés post-quantiques via HKDF-SHA256. Les 32 premiers octets
alimentent ML-DSA-87, les 32 seconds octets alimentent SLH-DSA-SHA2-256s.

### Budget de taille de bloc (signatures post-quantique)

| Composant | Taille |
|-----------|--------|
| Signature ML-DSA-87 | 4,6 Ko |
| Signature SLH-DSA-256s | 16 Ko |
| Total par entrée | ~23 Ko |
| 100 tx/bloc | ~3 Mo (faisable) |
| 500 tx/bloc | ~12 Mo (faisable) |
| 2 000 tx/bloc | ~48 Mo (nécessite limite de 100 Mo) |
