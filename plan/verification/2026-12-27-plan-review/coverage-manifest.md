# Generated coverage manifest check (2026-12-27)

Generated from all `CREATE TABLE` statements in main store modules and
all `pos_state` service names (service constants plus literal first
arguments to get/save/deletePosState and getPosStateByServicePrefix).

Result: tables 47/47 present, 0 missing, 0 extra, 0 duplicates; services
35/35 present, 0 missing, 0 extra, 0 duplicates.

## SQL tables (47)

| Table | Class |
|---|---|
| `access_grant` | Node-local |
| `access_permission` | Node-local |
| `accountBalance` | Include |
| `actionadmission` | Include |
| `anchor` | Include |
| `attestation_votes` | Include |
| `batchblock` | Node-local |
| `blocks` | Include |
| `chainblockqueue` | Node-local |
| `contractevent` | Include |
| `contracteventcancel` | Include |
| `contractresult` | Include |
| `evm_receipt` | Include |
| `lockobject` | Node-local |
| `matching` | Include |
| `matchingdaily` | Derived-recompute |
| `matchinglast` | Derived-recompute |
| `matchinglastday` | Derived-recompute |
| `multisign` | Include |
| `multisignaddress` | Include |
| `myserverblocks` | Node-local |
| `notification_delivery` | Node-local |
| `notification_nonce` | Node-local |
| `notification_subscription` | Node-local |
| `ordercancel` | Include |
| `orderresult` | Include |
| `orders` | Include |
| `outputs` | Include |
| `outputsmulti` | Include |
| `paymultisign` | Include |
| `paymultisignaddress` | Include |
| `pos_state` | Include |
| `security_entitlement` | Include |
| `security_snapshot` | Include |
| `settings` | Node-local |
| `social_group_members` | Include |
| `social_groups` | Include |
| `spend_index` | Include |
| `stake_bond_burns` | Include |
| `stake_bonds` | Include |
| `stake_deposits` | Include |
| `subtangle_permission` | Include |
| `tokens` | Include |
| `transactionstatus` | Node-local |
| `txreward` | Include |
| `userdata` | Include |
| `vault` | Include |

## pos_state services (35)

| Service | Class |
|---|---|
| `ancckpt` | Derived-recompute |
| `brfact` | Include |
| `postx` | Include |
| `valkey` | Include |
| `ordersettle` | Include |
| `posslash_ev` | Include |
| `posslash` | Include |
| `slashout` | Include |
| `slashprogress` | Include |
| `slash` | Include |
| `slotmap` | Include |
| `stakeact` | Include |
| `stakeconf` | Include |
| `pospreimg` | Include |
| `withdraw` | Include |
| `randao` | Include |
| `stake_bonds` | Include |
| `bridge_confirm` | Include |
| `consensusinvalid` | Include |
| `posexit` | Include |
| `exitnonce` | Include |
| `casper` | Include |
| `leak` | Include |
| `refout` | Include |
| `payoutscan` | Include |
| `reject` | Node-local |
| `genseed` | Include |
| `duty` | Include |
| `posvalidators` | Include |
| `pos` | Include |
| `attestation` | Include |
| `fee` | Include |
| `genesis` | Derived-recompute |
| `chainlen` | Derived-recompute |
| `prune` | Node-local |

## Class counts

- tables: {'Node-local': 11, 'Include': 33, 'Derived-recompute': 3}
- services: {'Derived-recompute': 3, 'Include': 30, 'Node-local': 2}
