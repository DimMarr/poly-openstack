# Poly-OpenStack — Spécification d'architecture

> Document de référence pour l'implémentation. Toute décision qui s'en écarte doit être
> reportée ici (section « Journal des décisions ») et motivée par un ADR (`docs/adr/`).
> Les termes techniques restent en anglais.

---

## 1. Objectif

Poly-OpenStack transforme un cluster Kubernetes en **cloud privé en libre-service**, à la manière
d'OpenStack. Un utilisateur se connecte à une console web et, dans son propre espace, lance des
machines virtuelles et des conteneurs, crée des volumes, ouvre des ports et expose ses charges
vers l'extérieur — **sans écrire de YAML ni utiliser kubectl**.

Nous écrivons la couche « produit » au-dessus de Kubernetes :

- une **API REST en Quarkus** ;
- un **contrôleur Quarkus** (pattern « operator » Kubernetes) qui gère les comptes ;
- une **console web en React**.

Livrables : dépôt Git (code + installation), `README.md` (ligne d'installation en tête, puis
choix d'outils justifiés), images publiées dans un registre joignable depuis le cluster, page web
de présentation du service.

---

## 2. Exigences non négociables (issues du sujet)

Chaque exigence a un identifiant réutilisé dans les tests d'acceptation (§ 14).

| ID | Exigence |
|----|----------|
| R1 | L'admin crée les comptes. Chaque utilisateur reçoit automatiquement **son namespace** et un **quota** fixé par l'admin : nombre de VM et de pods, CPU, mémoire, stockage (GPU : sans objet, voir § 3). |
| R2 | Chaque utilisateur télécharge depuis la console un **kubeconfig à son nom**, qui donne **exactement les mêmes droits** que la console. |
| R3 | Un utilisateur ne voit et ne gère que son namespace. Un dépassement de quota renvoie un **message clair**. |
| R4 | Aucun droit hors de son namespace (lecture comme écriture), impossible de modifier son propre quota ou ses droits. **Les droits sont appliqués par Kubernetes** : une requête forgée vers le namespace d'un autre est refusée par l'API Kubernetes. |
| R5 | Réseau : les VM et pods d'un utilisateur ne joignent pas ceux d'un autre. **Tout est fermé par défaut** ; l'utilisateur ouvre lui-même ses ports. |
| R6 | Un utilisateur ne peut ni dépasser son quota ni priver les autres de leur part. |
| R7 | L'admin voit tous les namespaces et peut agir dans chacun. |
| R8 | VM : lancement depuis une image (≥ 2 au choix) et un gabarit défini par l'admin, avec clé SSH. Start / stop / restart / delete. |
| R9 | Conteneurs : pod seul ou Deployment (image, réplicas, env, ports). Scale / update / delete. |
| R10 | Ressources demandées (CPU, mémoire) pour VM comme pour conteneurs. |
| R11 | Volumes : créer, attacher à une VM ou un conteneur, détacher. |
| R12 | Ouvrir des ports (groupes de sécurité) et rendre une charge joignable depuis l'extérieur (« IP flottante », voir § 3). |
| R13 | Vue admin : nœuds, leurs ressources, ce qu'ils exécutent, **migration à chaud d'une VM en un clic**. |
| R14 | Console : accès à tout ce qui précède, avec état, adresse et nœud de chaque VM et pod, **mis à jour en temps réel**. |
| R15 | **Kubernetes est la source de vérité** : tout ce que Poly-OpenStack gère est une ressource Kubernetes, relue à chaque requête. Aucune copie ailleurs. Une base n'est autorisée que pour des données techniques (identifiants et mots de passe hachés, sessions, journal). |
| R16 | Conséquences de R15 : on peut redémarrer l'API sans rien perdre ; plusieurs réplicas affichent la même chose ; la console montre toujours l'état réel du cluster. |
| R17 | **Installation en une ligne** sur le cluster, sans action manuelle avant ni après (hors prérequis Talos, § 3.2), **relançable sans rien casser ni dupliquer**. À la fin : console joignable depuis le réseau de l'école et compte admin existant. |

Bonus (« pour aller plus loin ») : écran de VM et logs de pods dans le navigateur, snapshots de VM
et de volumes, IdP externe, import d'image par l'admin avec avancement.

---

## 3. Environnement cible

### 3.1 Contraintes de notre cluster

| Élément | Situation | Conséquence |
|---------|-----------|-------------|
| Distribution | **Talos Linux** v1.14.7, Kubernetes v1.36.1, déjà installé | OS immuable : tout réglage système passe par la machine config Talos, que nous ne modifions pas. Extensions présentes : `intel-ucode`, `qemu-guest-agent` uniquement. |
| Nœuds | **Un seul nœud** `dungbomb-1` (control-plane sans taint, VM avec virtualisation imbriquée) : 6 vCPU, 7,4 GiB allouables (~3,9 GiB libres), disque 34 Go (~25 GiB libres) | Contrainte définitive (pas d'autre machine) : migration à chaud implémentée mais non démontrable (ADR 0015). Tout est dimensionné pour un nœud. |
| CNI | **Cilium**, déjà installé (`kube-proxy-replacement=true`, tunnel VXLAN, **Ingress désactivé**, pas d'IngressClass) | On s'appuie sur Cilium pour l'isolation réseau. On ne réinstalle ni ne reconfigure le CNI. |
| GPU | **Aucun** | Pas de GPU Operator. Le champ GPU du quota n'est pas implémenté ; le README l'explique. |
| IP | **Une seule IP (162.38.112.223), pas d'IP flottante** | Pas de Service `LoadBalancer`. Exposition par **NodePort** (IP du nœud + port), console comprise (ADR 0008, 0010). |
| Stockage | **Aucune StorageClass**, pas d'`iscsi-tools` | Longhorn impossible sans modifier Talos : **local-path-provisioner** (RWO, ADR 0007). |
| Métriques | Pas de metrics-server | Vue nœuds en capacité / requests (ADR 0016). |
| KubeVirt | v1.10.0 déjà installé à la main, 65 instancetypes communs | L'installation l'adopte (même version) ; nos gabarits sont labellisés (ADR 0012). |
| PodSecurity | Talos applique `baseline` par défaut | Les namespaces `local-path-storage`, `kubevirt`, `cdi` doivent être labellisés `privileged`. |

### 3.2 Prérequis (hors ligne d'installation)

Le sujet impose une installation sur un cluster **nu** (« son réseau de pods et rien d'autre »),
sans action manuelle avant. Les choix des ADR 0007 et 0008 ramènent les prérequis à :

1. Un CNI **Cilium** (isolation réseau). C'est le réseau de pods du cluster nu.
2. Virtualisation matérielle exposée au nœud (`/dev/kvm`, ici virtualisation imbriquée, présente).
   À défaut, `install.sh` active l'émulation logicielle de KubeVirt.
3. Ports **30000–32767** du nœud et **6443** de l'API Kubernetes joignables depuis le réseau de
   l'école (6443 vérifié ; plage NodePort à vérifier).

Aucune modification de la configuration Talos n'est nécessaire. Le script d'installation
**vérifie** ces prérequis (§ 12.2) et échoue avec un message explicite s'il en manque un.

---

## 4. Vue d'ensemble

```
 Réseau école                     Cluster Talos (CNI Cilium)
 ─────────────                    ──────────────────────────────────────────────────────────────
 Navigateur ──HTTPS IP nœud:30443─▶ polyopenstack-console (Nginx, Service NodePort)
                                     ├─ /          → SPA React
                                     └─ /api, /ws  → polyopenstack-api (Quarkus, ×N)
                                                        │  Impersonate-User: polyopenstack:<user>
                                                        ▼
 kubectl ───x509 :6443──────────────────────────▶ kube-apiserver ◀──watch PolyUser── polyopenstack-operator
                                                   (RBAC, ResourceQuota)              (Quarkus, JOSDK)
                                                        │                                   │
                                                        ▼                                   │ crée
                                                       etcd                                 ▼
                                                         ns user-<name> + CCNP tenant : Namespace, ResourceQuota,
 Client externe ──IP nœud:NodePort──▶ Service NodePort ──▶ VM / Pod     LimitRange, RoleBinding,
                                                                         CiliumNetworkPolicy, kubeconfig
 polyopenstack-api ──JDBC──▶ PostgreSQL (hash mdp, sessions, audit)
 Briques installées : KubeVirt + CDI (VM, images), local-path-provisioner (volumes)
```

### Composants

| Composant | Rôle | Réplicas |
|-----------|------|----------|
| `polyopenstack-console` | SPA React servie par Nginx, point d'entrée unique (TLS, reverse-proxy `/api` et `/ws`), Service NodePort fixe 30443. Aucun état serveur. | 1 |
| `polyopenstack-api` | API REST + WebSocket. **Sans état** (hors PostgreSQL). Toute action utilisateur passe par l'**impersonation**. | 2 |
| `polyopenstack-operator` | Contrôleur `PolyUser` : matérialise chaque compte (namespace, quota, RBAC, réseau, kubeconfig). | 1, leader election activée |
| `polyopenstack-postgres` | Données techniques uniquement. StatefulSet + PVC `local-path`. | 1 |
| KubeVirt + CDI | VM (pods `virt-launcher`), import d'images, migration à chaud. | — |
| local-path-provisioner | StorageClass par défaut `local-path` (RWO). | — |
| Cilium (existant) | Isolation (`CiliumNetworkPolicy`, `CiliumClusterwideNetworkPolicy`), NodePort. | — |

---

## 5. Choix techniques (à reprendre dans le README)

| Besoin | Choix | Pourquoi | Alternative écartée |
|--------|-------|----------|---------------------|
| VM sur Kubernetes | KubeVirt | Standard de fait, VM = pod, migration à chaud native | — |
| Images de VM | CDI (`DataSource`, `DataVolume`) | Import/clonage d'images disque, avancement visible | Images conteneur (`containerDisk`) : pas de disque persistant |
| Gabarits | `VirtualMachineClusterInstancetype` | Objet KubeVirt natif, géré par l'admin, référencé par les VM | Gabarits dans PostgreSQL : viole R15 |
| Stockage | local-path-provisioner (ADR 0007) | Aucun prérequis Talos, empreinte mémoire minime, un seul nœud de toute façon | Longhorn (exige `iscsi-tools` dans l'image Talos, lourd, réplication inutile sur 1 nœud), Rook-Ceph (disque dédié) |
| Isolation réseau | `CiliumClusterwideNetworkPolicy` deny par tenant + `CiliumNetworkPolicy` (ADR 0009) | Cilium déjà présent ; règles deny prioritaires, entités (`world`) | `NetworkPolicy` standard (ni deny ni `world`) |
| Exposition | Service `NodePort` | Aucune IP supplémentaire disponible | `LoadBalancer` (impossible sans IP) |
| Entrée HTTP | Nginx de la console en NodePort fixe 30443 (ADR 0008) | Cilium Ingress désactivé sur le cluster ; aucun composant en plus | Cilium Ingress (reconfiguration de Cilium), Traefik / ingress-nginx (composant de plus) |
| Comptes | CRD `PolyUser` + contrôleur | Comptes = ressources Kubernetes (R15), réconciliation idempotente | Création impérative par l'API (états partiels si crash) |
| Identité kubectl | Certificat x509 via l'API `CertificateSigningRequest` | Natif, aucun IdP requis | OIDC (bonus) |
| Application des droits | Impersonation Kubernetes | Kubernetes applique RBAC et quotas à chaque requête de la console (R4) | Contrôle des droits dans l'API (viole R4) |
| API / contrôleur | Quarkus (`quarkus-kubernetes-client`, `quarkus-operator-sdk`) | Imposé (Quarkus ou Spring) ; JOSDK intégré | — |
| Base technique | PostgreSQL | Hash de mots de passe, sessions, audit ; persiste via PVC | Secrets Kubernetes (possible mais pas d'audit requêtable) |

---

## 6. Dépôt

Monorepo. Java 21, Maven multi-module pour la partie Quarkus.

```
poly-openstack/
├── CLAUDE.md
├── README.md                    # ligne d'installation en tête, puis choix justifiés
├── install.sh                   # la ligne d'installation télécharge et exécute ce script
├── pom.xml                      # parent Maven (modules ci-dessous)
├── model/                       # classes partagées : PolyUser (CRD), constantes (labels, noms)
├── operator/                    # contrôleur PolyUser (quarkus-operator-sdk)
├── api/                         # API REST + WebSocket (Quarkus)
├── console/                     # React + Vite + TypeScript
├── deploy/
│   ├── charts/polyopenstack/        # chart Helm : CRD, RBAC, api, operator, console, postgres
│   ├── catalog/                 # gabarits (instancetypes) et images (DataSource / DataVolume)
│   └── addons/                  # versions épinglées de local-path-provisioner, KubeVirt, CDI
├── website/                     # page de présentation (statique)
├── tests/e2e/                   # tests d'acceptation (§ 14)
├── .github/workflows/           # CI : build, tests, images et chart OCI sur GHCR
└── docs/
    ├── ARCHITECTURE.md          # ce document
    ├── RELEASE.md               # procédure de publication d'une version
    └── adr/                     # Architecture Decision Records
```

Images publiées sur **GHCR** : `ghcr.io/dimmarr/polyopenstack-api`, `polyopenstack-operator`,
`polyopenstack-console`, et le chart Helm en artefact OCI `ghcr.io/dimmarr/charts/polyopenstack`.
Build via GitHub Actions ; images Quarkus construites avec `quarkus-container-image-jib`.
Tag = version semver + `latest`.

---

## 7. Conventions Kubernetes

### 7.1 Noms

| Objet | Nom |
|-------|-----|
| Groupe API des CRD | `polyopenstack.polytech.fr` |
| Namespace système | `polyopenstack-system` |
| Namespace des images | `polyopenstack-images` |
| Namespace utilisateur | `user-<name>` |
| Utilisateur Kubernetes (CN du certificat, impersonation) | `polyopenstack:<name>` |
| Groupes Kubernetes | `polyopenstack:users`, `polyopenstack:admins` |
| ClusterRoles | `polyopenstack-user`, `polyopenstack-admin`, `polyopenstack-api`, `polyopenstack-operator`, `polyopenstack-flavor-reader` |
| Roles dans `polyopenstack-images` | `polyopenstack-image-reader` (groupe `polyopenstack:users`), `polyopenstack-image-clone` (ADR 0018) |
| Secret kubeconfig | `polyopenstack-kubeconfig` dans `user-<name>` |

`<name>` : `^[a-z][a-z0-9-]{0,29}[a-z0-9]$`, 2 à 31 caractères (`user-<name>` doit être un nom de
namespace valide, donc ne pas finir par `-`). Vérifié à l'admission par une règle CEL de la CRD.

### 7.2 Labels

| Label | Sur | Valeur |
|-------|-----|--------|
| `app.kubernetes.io/managed-by` | tout ce que Poly-OpenStack crée | `polyopenstack` |
| `polyopenstack.polytech.fr/owner` | namespace et objets d'un utilisateur | `<name>` |
| `polyopenstack.polytech.fr/workload` | pods, `virt-launcher`, Services | nom de la VM ou du Deployment |
| `polyopenstack.polytech.fr/sg-<sgname>` | pods et VM (template) | `"true"` si le groupe de sécurité est attaché |

---

## 8. La CRD `PolyUser` et le contrôleur

### 8.1 Rôle

`PolyUser` est une ressource **de portée cluster** qui représente un compte Poly-OpenStack.
L'**admin** décide (via la console, l'API écrit le `PolyUser`) ; le **contrôleur** (programme) exécute
et maintient l'état réel conforme à la spec. Dans la doc et le code, on dit « contrôleur PolyUser »,
pas « opérateur », pour éviter la confusion avec une personne.

### 8.2 Schéma

```yaml
apiVersion: polyopenstack.polytech.fr/v1
kind: PolyUser
metadata:
  name: alice
spec:
  displayName: Alice Martin
  role: user                 # user | admin
  suspended: false           # true : RoleBinding retiré, connexion refusée
  quota:                     # ignoré si role=admin ; champ absent = valeur defaultQuota du chart
    vms: 3                   # count/virtualmachines.kubevirt.io
    pods: 10                 # pods (inclut les virt-launcher)
    cpu: "8"                 # requests.cpu (pas de limits.cpu, ADR 0011)
    memory: 16Gi             # requests.memory et limits.memory
    storage: 100Gi           # requests.storage
    volumes: 10              # persistentvolumeclaims
    nodePorts: 5             # services.nodeports
status:
  phase: Ready               # Pending | Ready | Error
  message: ""                # cause lisible d'une phase Error
  namespace: user-alice      # absent pour un admin
  kubeconfigSecret: polyopenstack-kubeconfig
  certificateNotAfter: "2027-12-14T00:00:00Z"
  observedGeneration: 3
  conditions: []             # NamespaceReady, QuotaReady, RbacReady, NetworkReady, CredentialsReady
```

- `status` est un subresource ; seul le contrôleur l'écrit.
- Validation dans la CRD : règle CEL sur `metadata.name`, formats de quantités, compteurs ≥ 0,
  `role` enum (défaut `user`). Colonnes `kubectl get polyusers` : rôle, suspendu, phase, namespace.
- Les classes Java vivent dans `model/` ; le YAML de la CRD est généré par l'extension et copié
  dans le chart (`deploy/charts/polyopenstack/crds/`).

### 8.3 Réconciliation (idempotente, ordre fixe)

Pour chaque `PolyUser` de `role: user` :

1. **Namespace** `user-<name>`, labels :
   `polyopenstack.polytech.fr/owner=<name>`,
   `pod-security.kubernetes.io/enforce=baseline` (interdit les pods privilégiés créés via kubectl),
   `alpha.kubevirt.io/auto-memory-limits-ratio=1` (limite mémoire du `virt-launcher` égale à sa
   demande : une VM compte autant dans `limits.memory` que dans `requests.memory`, ADR 0021).
2. **ResourceQuota** `polyopenstack-quota` depuis `spec.quota`, avec en plus
   `services.loadbalancers: 0`.
3. **LimitRange** `polyopenstack-defaults` : requests/limits par défaut pour les conteneurs (sinon un pod
   sans requests est refusé par le quota). Valeurs dans la config du contrôleur.
4. **RoleBinding** `polyopenstack-user` → ClusterRole `polyopenstack-user`, sujet `User polyopenstack:<name>`.
   Absent si `suspended: true`. Dans la même étape, **RoleBinding** `polyopenstack-image-clone-<name>`
   dans `polyopenstack-images` pour le ServiceAccount `default` de `user-<name>` (clonage des
   images, ADR 0018).
5. **CiliumClusterwideNetworkPolicy** `polyopenstack-tenant-<name>` (deny inter-tenants) et
   **CiliumNetworkPolicy** de base (§ 10.1).
6. **Identifiants** : si le Secret `polyopenstack-kubeconfig` (clé `kubeconfig`) est absent, expire
   dans moins de 30 jours, ou a été émis pour un autre groupe ou une autre URL d'API (annotations
   du Secret) → génération d'une clé, CSR, approbation, construction du kubeconfig (§ 9.3).
7. Mise à jour du `status` : une condition par étape (`NamespaceReady`, `QuotaReady`, `RbacReady`,
   `NetworkReady`, `CredentialsReady`). Une étape en échec passe sa condition à `False`, les
   suivantes à `Unknown`, la phase à `Error` avec `status.message`, et la réconciliation est
   relancée 30 s plus tard.

Chaque objet est écrit par **server-side apply** de l'objet complet (gestionnaire de champs
`polyopenstack-operator`) : relancer ne duplique rien et réécrit ce qui a été modifié à la main.
Chaque compte est réconcilié à nouveau toutes les 10 minutes (réparation des dérives), sans
informer sur les objets fils (mémoire).

Pour `role: admin` : ClusterRoleBinding `polyopenstack-admin-<name>` → `polyopenstack-admin` (absent
si `suspended: true`), kubeconfig stocké dans `polyopenstack-system` (Secret
`polyopenstack-kubeconfig-<name>`). Pas de namespace ni de quota.

**Changement de rôle** : `user` → `admin` retire le RoleBinding `polyopenstack-user` et le kubeconfig
du namespace, qui reste (avec son contenu, supprimé avec le compte) ; `admin` → `user` retire le
ClusterRoleBinding et le kubeconfig admin. Le kubeconfig est réémis avec le nouveau groupe.

**Suppression** : tous les objets namespacés portent une `ownerReference` vers le `PolyUser` ; le
Namespace aussi, ce qui supprime son contenu en cascade. Un finalizer
`polyopenstack.polytech.fr/cleanup` supprime ce qui n'est pas couvert (ClusterRoleBinding admin, CSR
restante, CCNP du tenant). Les lignes PostgreSQL orphelines sont purgées par l'API elle-même
(ADR 0003), le contrôleur n'appelle jamais l'API. Note : un certificat x509
ne se révoque pas ; une fois le RoleBinding supprimé, il ne donne plus que les droits du groupe
`polyopenstack:users` (lecture du catalogue). Un nom supprimé ne peut pas être réutilisé avant
l'expiration de ses certificats (ADR 0006).

Le contrôleur tourne avec **leader election** (une seule instance active, 1 réplica par défaut).

---

## 9. Identité, authentification, autorisation

### 9.1 Principe

**Kubernetes applique les droits, pas l'API.** Pour toute requête utilisateur, l'API appelle
l'API Kubernetes **en impersonant** l'utilisateur :

```
Impersonate-User:  polyopenstack:alice
Impersonate-Group: polyopenstack:users
```

Un utilisateur qui forge une requête vers le namespace d'un autre reçoit donc un `403` **de
Kubernetes**. Le kubeconfig téléchargé porte la même identité (`CN=polyopenstack:alice`,
`O=polyopenstack:users`) : mêmes droits que la console (R2).

L'admin est traité de la même façon : impersonation de `polyopenstack:<admin>` avec le groupe
`polyopenstack:admins`, lié à la ClusterRole `polyopenstack-admin`.

### 9.2 ClusterRoles

`polyopenstack-user` (liée par RoleBinding dans **son** namespace uniquement) :

| Groupe API | Ressources | Verbes |
|------------|------------|--------|
| `""` | pods, pods/log, services, persistentvolumeclaims, configmaps, secrets, events | get, list, watch, create, update, patch, delete (events : lecture) |
| `""` | resourcequotas, limitranges | get, list, watch (**lecture seule**) |
| `apps` | deployments, deployments/scale, replicasets | tout sauf deletecollection |
| `kubevirt.io` | virtualmachines, virtualmachineinstances | tout |
| `subresources.kubevirt.io` | virtualmachines/start, stop, restart, addvolume, removevolume ; virtualmachineinstances/vnc, console | update / get |
| `cdi.kubevirt.io` | datavolumes | tout |
| `cilium.io` | ciliumnetworkpolicies | tout **sauf** la politique de base (protégée, voir § 10.1) |
| `snapshot.storage.k8s.io` | volumesnapshots | tout (bonus) |

Plus, via le Role `polyopenstack-image-reader` dans `polyopenstack-images` lié au groupe
`polyopenstack:users` : `cdi.kubevirt.io/datavolumes/source` (create) et lecture des `datasources`.

**Clonage par les VM (ADR 0018)** : virt-controller crée les DataVolumes des
`dataVolumeTemplates` en vérifiant les droits du **ServiceAccount `default` du namespace de la
VM**, pas ceux de l'utilisateur. Le contrôleur crée donc, pour chaque tenant, un RoleBinding
`polyopenstack-image-clone-<name>` dans `polyopenstack-images` (Role `polyopenstack-image-clone`,
`datavolumes/source: create`) vers `ServiceAccount default` de `user-<name>`.

Et en lecture au niveau cluster (ClusterRoleBinding au groupe `polyopenstack:users`) :
`instancetype.kubevirt.io/virtualmachineclusterinstancetypes`,
`virtualmachineclusterpreferences` (get, list, watch).

L'utilisateur n'a **aucun** droit sur `polyusers`, `rolebindings`, `resourcequotas` (écriture),
`namespaces` (R4).

`polyopenstack-admin` : tout sur `polyusers`, lecture/écriture sur les ressources ci-dessus dans tous
les namespaces, lecture de `nodes` et des métriques, `virtualmachineinstancemigrations` (create),
gestion des instancetypes et du catalogue d'images.

`polyopenstack-api` (ServiceAccount de l'API) :
- `impersonate` sur `users` (sans restriction de nom possible) et sur `groups` avec
  `resourceNames: [polyopenstack:users, polyopenstack:admins]` ;
- `list`/`watch` cluster-wide des types diffusés en temps réel (§ 11.3) ;
- `get`/`list` sur `polyusers` (vérifier qu'un compte existe à la connexion et avant toute
  impersonation) et `create` sur `polyusers` (uniquement pour le compte admin initial, § 9.5) ;
- `get` sur les Secrets `polyopenstack-bootstrap` et de clé JWT dans `polyopenstack-system`
  (Role namespacé, `resourceNames` explicites).

> **Règle de sécurité dans le code de l'API** : n'impersoner que des noms `polyopenstack:<name>`
> correspondant à un `PolyUser` existant, jamais une valeur venant du client. Kubernetes ne peut
> pas restreindre l'impersonation par préfixe ; c'est le seul contrôle applicatif autorisé.

`polyopenstack-operator` (ServiceAccount du contrôleur) : gestion des namespaces, quotas, limitranges,
rolebindings, clusterrolebindings, CNP et CCNP, secrets ; `certificatesigningrequests` (create,
get, delete) et `/approval` (update) ; `approve` sur `signers` `kubernetes.io/kube-apiserver-client` ;
Lease de leader election et lecture de la ConfigMap `kube-root-ca.crt` (CA écrite dans les
kubeconfig) dans `polyopenstack-system`. RBAC ne restreint pas `create` par nom : la
limite porte sur ce que le contrôleur peut **lier**, le verbe `bind` restreint par `resourceNames`
aux rôles `polyopenstack-user`, `polyopenstack-admin` et `polyopenstack-image-clone`. Le contrôleur
ne détient pas lui-même ces droits et ne peut donc pas lier d'autre rôle (garde anti-escalade de
Kubernetes).

> **Règle de sécurité dans le code du contrôleur** : n'approuver que les CSR qu'il a lui-même
> créées, dont le sujet est exactement `CN=polyopenstack:<name>` et `O=polyopenstack:users` (ou
> `polyopenstack:admins` si `role: admin`). Ce droit d'approbation permettrait sinon d'émettre un
> certificat `system:masters`.

### 9.3 Émission du kubeconfig

1. Générer une paire de clés ECDSA P-256 en mémoire.
2. Créer une `CertificateSigningRequest` (`signerName: kubernetes.io/kube-apiserver-client`,
   `usages: [client auth]`, `expirationSeconds: 7776000` (90 jours, ADR 0006)).
3. L'approuver, attendre `status.certificate`.
4. Construire le kubeconfig : `server` = valeur de config `polyopenstack.kube.public-url` (ex.
   `https://<IP nœud control plane>:6443`), CA du cluster, certificat + clé, contexte avec
   `namespace: user-<name>`.
5. Écrire le Secret `polyopenstack-kubeconfig` ; supprimer la CSR.

**Vérifié sur Talos** (2026-12-14) : le kube-controller-manager tourne avec
`--cluster-signing-cert-file/--cluster-signing-key-file` et `--controllers=*`, le signer
`kubernetes.io/kube-apiserver-client` est donc actif. Un aller-retour CSR réel reste à tester.

### 9.4 Connexion à la console

- `POST /api/v1/auth/login` `{username, password}` → vérifie le hash **Argon2id** dans
  PostgreSQL **et** que le `PolyUser` existe et n'est pas `suspended` (la source de vérité reste
  Kubernetes). Un mot de passe dont le `PolyUser` n'existe plus est mis en tombe (ADR 0003).
- Réponse : JWT (smallrye-jwt) dans le cookie `polyopenstack_session`
  `HttpOnly; Secure; SameSite=Strict; Path=/`, durée 8 h, claims `sub=<name>`, `role`, `jti`.
- Table `sessions(jti, username, expires_at, revoked)` : permet la déconnexion et la révocation.
- **À chaque requête** (ADR 0020) : le `jti` doit être une session active, et le `PolyUser` exister,
  ne pas être suspendu ni en suppression, et avoir encore le rôle du jeton. Le rôle utilisé est
  celui du `PolyUser`. Changement de mot de passe, suspension ou changement de rôle par l'admin
  révoquent toutes les sessions du compte.
- Limitation : 5 échecs de connexion d'un compte en 15 min (comptés dans `audit_log`, donc
  partagés par les réplicas) → `429 TOO_MANY_ATTEMPTS`.
- La clé de signature JWT est un Secret Kubernetes partagé par les réplicas (créé par
  l'installation s'il n'existe pas).

### 9.5 Compte admin initial

Au démarrage, l'API (idempotent, sûr avec plusieurs réplicas) : si aucun `PolyUser` `role: admin`
n'existe, crée `PolyUser admin` et son mot de passe depuis le Secret
`polyopenstack-system/polyopenstack-bootstrap` (clé `password`). Ce Secret est généré par `install.sh`
s'il n'existe pas, jamais régénéré ensuite. `install.sh` affiche l'URL et la commande pour lire le
mot de passe.

---

## 10. Réseau

### 10.1 Politique de base (« tout fermé »)

**Isolation inter-tenants (ADR 0009)** : le contrôleur crée une `CiliumClusterwideNetworkPolicy`
`polyopenstack-tenant-<name>` (portée cluster, aucun droit utilisateur dessus) qui sélectionne les
endpoints de `user-<name>` et pose des règles **`ingressDeny` / `egressDeny`** vers tout endpoint
d'un autre namespace utilisateur (label de namespace `polyopenstack.polytech.fr/owner` ≠ `<name>`) et
`egressDeny` vers `host` / `remote-node`. Les règles deny l'emportent sur toute règle allow écrite
par l'utilisateur : l'isolation ne dépend plus de ce qu'il crée dans son namespace.

**Politique de base** : créée par le contrôleur dans chaque `user-<name>`, nom `polyopenstack-baseline`, label
`polyopenstack.polytech.fr/protected=true`. Elle sélectionne tous les endpoints du namespace et
n'autorise que :

- **ingress** : depuis le même namespace, et depuis les namespaces `polyopenstack-images` et `cdi`
  (pods CDI : clonage des images vers le tenant, suivi de l'avancement ; ADR 0019) ;
- **egress** : vers le même namespace, vers `kube-dns` (UDP/TCP 53), et vers `world`
  (accès Internet sortant pour les mises à jour des VM).

Tout le reste est refusé, en particulier tout trafic venant d'un autre namespace utilisateur (R5)
et l'accès à l'API Kubernetes et aux nœuds depuis les charges. Les pods utilisateurs ont
`automountServiceAccountToken: false` par défaut (défini par l'API à la création).

Protection : la ClusterRole `polyopenstack-user` donne les droits CNP ; pour empêcher la modification
de `polyopenstack-baseline` via kubectl, une `ValidatingAdmissionPolicy` (native, pas de webhook)
refuse update/delete des CNP portant `polyopenstack.polytech.fr/protected=true` pour le groupe
`polyopenstack:users`. Une seconde `ValidatingAdmissionPolicy` refuse pour ce groupe les Services avec
`externalIPs` (CVE-2020-8554), de type `LoadBalancer` ou `ExternalName`.

### 10.2 Groupes de sécurité

Un groupe de sécurité = une `CiliumNetworkPolicy` nommée `sg-<sgname>` :

```yaml
spec:
  endpointSelector:
    matchLabels: { polyopenstack.polytech.fr/sg-web: "true" }
  ingress:
    - fromEntities: [world]          # source « Internet / réseau école »
      toPorts: [{ ports: [{ port: "22", protocol: TCP }] }]
```

Sources proposées dans la console : `world` (extérieur du cluster) ou « même namespace ».
Attacher un groupe à une charge = ajouter le label `polyopenstack.polytech.fr/sg-<sgname>: "true"`
au template de la VM ou du Deployment (ADR 0023). Pour une VM en marche, l'API l'ajoute aussi à la VMI
et au pod `virt-launcher` : l'effet est immédiat, sans redémarrage, comme pour un pod seul. Un
Deployment remplace ses pods. La réponse l'indique (`LIVE`, `NEXT_START`, `ROLLOUT`). Un groupe attaché
ne peut pas être supprimé (`409 SECURITY_GROUP_IN_USE`) et un groupe inconnu est refusé à la création
d'une charge : un label orphelin ouvrirait des ports si un groupe de ce nom était créé ensuite.

**Vérifié sur le cluster** (ADR 0009, T6 et T7) : le trafic NodePort venant de l'extérieur est vu avec
l'identité `world`, et ouvrir un port à `world` n'ouvre rien aux autres namespaces utilisateurs.

### 10.3 Exposition (« IP flottante »)

Pas d'IP disponible : l'équivalent d'une IP flottante est un **Service `NodePort`**. L'API crée
`Service type: NodePort` sélectionnant `polyopenstack.polytech.fr/workload=<name>`, port choisi par
Kubernetes dans 30000–32767, comptabilisé par le quota `services.nodeports`. La console affiche
l'adresse `<IP d'un nœud>:<nodePort>`. Pour être joignable, le port doit aussi être ouvert par un
groupe de sécurité ; la console propose de le créer dans la même action (`openPort`, ADR 0023). Ce
groupe, du nom de l'exposition, sélectionne `workload=<name>` : rien ne redémarre, et il est supprimé
avec l'exposition. Une exposition est supprimée avec sa VM ou sa charge. Sans `openPort`, la réponse
dit si le port est ouvert (`open`).

À justifier dans le README : même fonction qu'une IP flottante (joignable depuis l'extérieur),
contrainte imposée par notre plage d'IP. Si une IP se libère : Cilium LB-IPAM avec une IP
**partagée** entre services (annotation `lbipam.cilium.io/sharing-key`).

### 10.4 Entrée de la console

Pas d'Ingress (Cilium Ingress désactivé sur le cluster, ADR 0008). Le Nginx de la console est le
point d'entrée unique : `/` → SPA, `/api` et `/ws` → Service ClusterIP `polyopenstack-api`. Il est
exposé par un Service `NodePort` **fixe** : `https://<IP nœud>:30443` (30080 redirige vers HTTPS).
TLS terminé par Nginx : certificat auto-signé généré par `install.sh` (Secret `polyopenstack-tls`,
SAN = IP du nœud), remplaçable.

---

## 11. API REST (Quarkus)

### 11.1 Règles générales

- Préfixe `/api/v1`. JSON. OpenAPI publiée (`smallrye-openapi`).
- **Aucune lecture depuis un cache** pour répondre à une requête : chaque `GET` interroge l'API
  Kubernetes avec le client impersoné (R15, R16).
- **Aucune donnée métier en base.** PostgreSQL : `credentials`, `sessions`, `audit_log` seulement,
  en JDBC direct (pas d'ORM). Tâche périodique (verrou consultatif PostgreSQL : un seul réplica à
  la fois) : compte admin initial, mots de passe orphelins, sessions expirées.
- Toute action d'écriture ajoute une ligne `audit_log(ts, username, action, target, result)`.
- Client Kubernetes : `quarkus-kubernetes-client` (fabric8). Un client par requête construit avec
  `withImpersonateUsername` / `withImpersonateGroups`. Modèles KubeVirt, CDI et Cilium : classes
  générées depuis les CRD par `io.fabric8:java-generator-maven-plugin` dans `model/`, ou
  `GenericKubernetesResource` (fabric8 7.x ne publie plus `kubevirt-client`, ADR 0002).
- Les DTO exposés à la console sont des vues simplifiées ; ne jamais renvoyer l'objet Kubernetes brut.

### 11.2 Erreurs

| Cas Kubernetes | Réponse API | Message |
|----------------|-------------|---------|
| `403` contenant `exceeded quota` | `409` `QUOTA_EXCEEDED` | « Quota dépassé : <ressource> demandé <x>, utilisé <y>, limite <z> » (parser le message Kubernetes) |
| `403` autre | `403` `FORBIDDEN` | « Action non autorisée » |
| `404` | `404` `NOT_FOUND` | — |
| `409` AlreadyExists | `409` `ALREADY_EXISTS` | — |
| `422` Invalid | `400` `INVALID` | détail des champs |

Format : `{ "code": "...", "message": "...", "details": {...} }` (ADR 0020). `code` est stable,
`message` est en **français** et affiché tel quel. Quand Kubernetes a refusé,
`details.source = "kubernetes"` et `details.kubernetesMessage` porte son message ; un dépassement
de quota liste `details.resources[]` (`resource`, `label`, `requested`, `used`, `limit`), avec
`source` `kubernetes` ou `preflight`.

Ce tableau ne couvre que les refus **synchrones**. Les refus de quota sur les pods `virt-launcher`,
les pods d'un Deployment et les pods CDI sont **asynchrones** (la VM ou le Deployment est créé,
puis ses pods sont refusés). D'où (ADR 0011) : une **vérification préalable** du quota par l'API
(lecture de `ResourceQuota.status` en impersonation, `409 QUOTA_EXCEEDED` sans rien créer), et un
champ `problem` dans les DTO de VM et de charges, alimenté par les conditions et événements.

### 11.3 Temps réel (R14)

- WebSocket `/ws/events` (`quarkus-websockets-next`), authentifié par le cookie JWT.
- Chaque réplica de l'API ouvre des **watches** (ServiceAccount `polyopenstack-api`) sur : pods,
  virtualmachines, virtualmachineinstances, deployments, persistentvolumeclaims, services,
  datavolumes, virtualmachineinstancemigrations, nodes.
- Chaque événement est envoyé **uniquement** aux sessions dont le namespace correspond (toutes pour
  un admin), sous forme de **signal minimal** : `{ kind, namespace, name, eventType }`.
- La console réagit en **invalidant** la requête TanStack Query correspondante, qui relit via REST
  (donc avec l'identité de l'utilisateur, RBAC appliqué). Les données affichées ne passent jamais
  par le canal non impersoné.

### 11.4 Endpoints

Utilisateur (namespace implicite = celui de l'utilisateur connecté ; un admin peut passer
`?namespace=`, et doit le faire sur les routes namespacées puisqu'il n'a pas de namespace). Le
paramètre est transmis à Kubernetes pour **tout** compte, sans contrôle par l'API : hors de son
namespace, un utilisateur reçoit le `403` de Kubernetes (T3, ADR 0020).

| Méthode | Chemin | Action |
|---------|--------|--------|
| POST | `/auth/login`, `/auth/logout` | Session |
| GET | `/me` | Profil, rôle, namespace |
| GET | `/me/quota` | Limites et consommation (`ResourceQuota.status`) |
| GET | `/me/kubeconfig` | Télécharge le kubeconfig (lu dans le Secret via impersonation) |
| GET | `/flavors` | Gabarits (instancetypes) |
| GET | `/images` | Images disponibles (DataSource de `polyopenstack-images`) |
| GET/POST | `/vms` | Lister / créer `{name, image, flavor, sshPublicKey, volumes[], securityGroups[]}` |
| GET/DELETE | `/vms/{name}` | Détail (état, IP, nœud) / supprimer |
| POST | `/vms/{name}/start`, `/stop`, `/restart` | Subresources KubeVirt |
| GET/POST | `/workloads` | Lister / créer `{name, kind: Pod|Deployment, image, replicas, env, ports, cpu, memory, volumes[], securityGroups[]}` |
| GET/PATCH/DELETE | `/workloads/{name}` | Détail / update (image, env, cpu, memory) / supprimer |
| POST | `/workloads/{name}/scale` | `{replicas}` |
| GET | `/pods` | Pods avec état, IP, nœud, `problem` |
| GET/POST/DELETE | `/volumes`, `/volumes/{name}` | `{name, size}` ; PVC `local-path` créé par un `DataVolume` vide (ADR 0022), état et utilisateurs (`usedBy`) |
| POST | `/volumes/{name}/attach`, `/detach` | `{target: {kind: vm|workload, name}, mountPath}` ; la réponse dit l'effet (`HOTPLUG`, `NEXT_START`, `ROLLOUT`, `RECREATED`) |
| GET/POST/PUT/DELETE | `/security-groups`, `/security-groups/{name}` | CNP `sg-*` : `{name, rules: [{port, protocol, source: world|namespace}]}`, cibles (`attachedTo`) |
| POST | `/security-groups/{name}/attach`, `/detach` | `{target: {kind: vm|workload, name}}` ; la réponse dit l'effet |
| GET/POST/DELETE | `/exposures`, `/exposures/{name}` | Services NodePort : `{name?, target, port, protocol, openPort}`, adresse externe et état du port (`open`) |

Admin (`/admin/...`, rôle admin requis côté API **et** droits Kubernetes via le groupe
`polyopenstack:admins`) :

| Méthode | Chemin | Action |
|---------|--------|--------|
| GET/POST | `/admin/users` | Lister / créer (`PolyUser` + credentials) |
| GET/PATCH/DELETE | `/admin/users/{name}` | Modifier quota, suspendre, supprimer |
| GET | `/admin/namespaces` | Tous les namespaces utilisateurs et leur consommation |
| GET | `/admin/nodes` | Nœuds : capacité, allocation, pods et VM exécutés |
| POST | `/admin/vms/{namespace}/{name}/migrate` | Crée une `VirtualMachineInstanceMigration` |
| GET/POST/DELETE | `/admin/flavors`, `/admin/flavors/{name}` | Instancetypes labellisés `polyopenstack.polytech.fr/flavor=true` (les autres ne sont ni listés ni supprimables) |
| GET/POST | `/admin/images` | Catalogue ; import avec avancement (bonus) |
| GET | `/admin/audit` | Journal d'audit, du plus récent au plus ancien (`?before=`, `?username=`, `?limit=`) |

Le contrat est publié en OpenAPI sur `/api/openapi` (et exporté par la CI).

### 11.5 Détails de mise en œuvre

**VM** : `VirtualMachine` avec `runStrategy: Always` (stop = `Halted`),
`instancetype` → `VirtualMachineClusterInstancetype`, `dataVolumeTemplates` clonant la
`DataSource` choisie (StorageClass `local-path`, `volumeMode: Filesystem`,
`accessModes: [ReadWriteOnce]`, ADR 0007), interface réseau **pod en `masquerade`** avec une
adresse MAC fixe tirée à la création (sinon KubeVirt en change à chaque démarrage et Debian, dont le
netplan est lié à la première, perd le réseau), clé SSH via
`cloudInitNoCloud.userData` (`ssh_authorized_keys`). Labels `workload` et `sg-*` dans
`spec.template.metadata.labels` (propagés au pod `virt-launcher`). Disque racine
`<vm>-root` de taille fixe (config `polyopenstack.vms.root-disk-size`, 5 Gi par défaut, au moins
la taille virtuelle de chaque image), supprimé avec la VM ; volumes demandés à la création
attachés comme disques `vol-<pvc>`. La clé SSH (format OpenSSH vérifié) est écrite comme chaîne
JSON dans le `cloud-config` : son commentaire ne peut pas injecter d'autre directive.
Start / stop / restart passent par les subresources `subresources.kubevirt.io` en impersonation ;
un état incompatible (déjà arrêtée…) renvoie `409 INVALID_STATE`.

**Vérification préalable d'une VM** (ADR 0011, 0021) : un pod, `requests.cpu` = vCPU × 100m + 5m,
`requests.memory` = mémoire invitée + 291 Mi + 8 Mi par vCPU, `limits.memory` = mémoire invitée +
315 Mi + 8 Mi par vCPU, un PVC et la taille du disque racine + 6 % (surcoût CDI) en
`requests.storage`. Un volume déjà utilisé (`409 VOLUME_IN_USE`) ou un disque racine `<vm>-root`
déjà existant (`409 ALREADY_EXISTS`) est refusé. Le nombre de VM n'est pas vérifié par l'API : Kubernetes refuse la
`VirtualMachine` de façon synchrone (T5). Le champ `problem` d'une VM vient de sa condition
`Failure`, sinon du dernier événement `Warning` du démarrage en cours (VM, VMI, ou erreur du disque racine ;
les étapes normales du clonage CDI sont ignorées), tant qu'elle n'est pas dans l'état demandé ; un refus de quota y est traduit en message français.

**Conteneurs** : `Deployment` ou pod seul, un conteneur, label `workload` et `sg-*` sur le pod,
`automountServiceAccountToken: false`. Mémoire : limite égale à la demande. CPU : demande, et une
limite d'au moins 500m (sinon celle du LimitRange, inférieure à une grande demande, rendrait le pod
invalide). Vérification préalable du quota : réplicas × ressources à la création, réplicas ajoutés
au scale, pod supplémentaire de la mise à jour progressive au PATCH. Un pod seul est immuable : le
modifier le supprime puis le recrée. Le champ `problem` vient de la condition `ReplicaFailure`
(quota), sinon de l'état des pods (image introuvable, arrêts en boucle, pas de nœud). VM,
Deployments et pods seuls partagent les mêmes noms (`409 ALREADY_EXISTS`), car les Services
sélectionnent `workload=<nom>`.

**Volumes** (ADR 0022) : PVC `local-path` RWO (VM et conteneurs), créé par un `DataVolume` CDI
`blank` de même nom qui y écrit un `disk.img` vide : KubeVirt ne sait pas attacher à chaud un PVC
sans image. Un seul utilisateur à la fois (`409 VOLUME_IN_USE`). Attacher à une VM en marche :
hotplug (`addvolume`, sans feature gate) ; un PVC créé avec kubectl, ou un disque donné à la création
de la VM, ne change que VM arrêtée. À un Deployment : patch du template, stratégie `Recreate` (deux
générations de pods n'écrivent jamais sur les mêmes fichiers). À un pod seul : recréation. La réponse
l'indique. Les conteneurs montent le sous-répertoire `data` du volume, sans voir `disk.img`.

**Migration** : seul l'admin peut la déclencher. **Impossible sur notre cluster** (un seul
nœud, contrainte définitive) : l'API refuse avec un message clair si la VMI n'est pas
`LiveMigratable` ou s'il n'existe pas d'autre nœud (ADR 0015). **Risque** sur un cluster multi-nœud : pendant la migration, deux
pods `virt-launcher` existent et comptent dans le quota du namespace ; prévoir une marge dans le
LimitRange/quota ou documenter la limite.

**Adresses** : IP du pod ou de la VMI (`status.interfaces[0].ipAddress`), nœud
(`status.nodeName`), adresse externe = `<IP nœud>:<nodePort>` si une exposition existe.

---

## 12. Installation

### 12.1 La ligne

```bash
curl -sfL https://raw.githubusercontent.com/DimMarr/poly-openstack/main/install.sh | sh
```

Exécutée depuis une machine qui a `kubectl`, `helm` et `openssl`, avec un kubeconfig admin.
Comme le script est lu sur l'entrée standard, il n'a **pas** de copie locale du dépôt : il installe
le chart publié en OCI (`oci://ghcr.io/dimmarr/charts/polyopenstack`) et applique les manifestes du
catalogue depuis les URL brutes épinglées sur le tag de version (ADR 0014).

### 12.2 Étapes de `install.sh` (toutes idempotentes)

0. **Vérifications** : `kubectl`, `helm`, `openssl` présents ; accès cluster-admin ; Cilium présent.
   Échec explicite sinon.
1. Namespaces `local-path-storage`, `kubevirt`, `cdi` labellisés PodSecurity `privileged`.
2. **local-path-provisioner** (version épinglée), StorageClass `local-path` par défaut.
3. **KubeVirt** : manifest opérateur épinglé + CR `KubeVirt` (adopte le CR existant). `kubectl wait`
   sur `Available`. Si aucun nœud n'expose `devices.kubevirt.io/kvm` : `useEmulation: true`.
4. **CDI** : manifest épinglé + CR `CDI` (adopte le CR existant ; pods d'import et de clonage
   petits, `HonorWaitForFirstConsumer`). `kubectl wait`.
5. **Catalogue** : `polyopenstack-images` + `DataVolume`/`DataSource` pour 2 images légères
   (Debian 12 genericcloud, Alpine cloud-init ; URL et sommes de contrôle épinglées) +
   instancetypes `polyopenstack-small|medium|large`. Attend la fin des imports.
6. **Secrets générés s'ils n'existent pas** : `polyopenstack-bootstrap` (mot de passe admin),
   `polyopenstack-jwt`, `polyopenstack-postgres`, `polyopenstack-tls`.
7. **Poly-OpenStack** : CRD du chart appliquées (`helm show crds … | kubectl apply --server-side`,
   car Helm n'installe les CRD de `crds/` qu'une fois et ne les met jamais à jour), puis
   `helm upgrade --install polyopenstack oci://…` (RBAC, ValidatingAdmissionPolicies, PostgreSQL,
   contrôleur, API, console). `--wait`.
8. Affiche l'URL `https://<IP du nœud>:30443` et la commande de lecture du mot de passe admin.

Relancer le script ne recrée ni ne régénère rien d'existant (`helm upgrade --install`,
`kubectl apply`, secrets créés seulement si absents).

---

## 13. Console React

- Vite + TypeScript + React Router + TanStack Query. Librairie UI au choix (sobre).
- Pages : connexion ; tableau de bord (quota et consommation) ; VM (liste, création, détail, actions) ;
  conteneurs ; volumes ; groupes de sécurité ; expositions ; téléchargement du kubeconfig.
  Admin : utilisateurs (création, quota, suspension) ; nœuds (ressources, charges exécutées,
  bouton « migrer ») ; tous les namespaces ; gabarits ; images.
- Chaque liste affiche état, adresse et nœud ; mise à jour par invalidation via `/ws/events`.
- Les erreurs `QUOTA_EXCEEDED` sont affichées telles que renvoyées par l'API (message clair, R3).
- Bonus : écran VM (noVNC via `/api/v1/vms/{name}/vnc` relayé par l'API), logs des pods en flux.

---

## 14. Tests d'acceptation

Automatisés dans `tests/e2e/` (script bash + kubectl + curl, ou JUnit), exécutables sur le cluster.

| Test | Vérifie |
|------|---------|
| T1 | Créer `alice` → namespace, quota, RoleBinding, CNP, kubeconfig présents (R1, R2) |
| T2 | Avec le kubeconfig d'alice : `kubectl get pods -n user-bob` → `Forbidden` (R4) |
| T3 | Via l'API connecté en alice, requête forgée `?namespace=user-bob` → `403` venant de Kubernetes (R4) |
| T4 | Alice tente `kubectl edit resourcequota` et `kubectl delete cnp polyopenstack-baseline` → refusé (R4, R5) |
| T5 | Dépasser le quota de VM → `409 QUOTA_EXCEEDED` avec message lisible (R3, R6) |
| T6 | Pod d'alice → pod de bob (curl) : bloqué ; pod d'alice → pod d'alice : OK (R5) |
| T7 | Groupe de sécurité port 22 `world` + exposition NodePort → SSH vers la VM depuis l'extérieur OK ; depuis un pod de bob : bloqué (R12, R5) |
| T8 | Créer une VM de chaque image, start/stop/restart/delete (R8) |
| T9 | Deployment : scale 1→3, changement d'image, delete (R9) |
| T10 | Volume : création, attach VM, attach Deployment, detach (R11) |
| T11 | Migration à chaud via l'API admin → VMI sur un autre nœud, sans interruption du ping (R13) |
| T12 | `kubectl delete pod` de l'API pendant l'usage → aucune perte ; 2 réplicas renvoient les mêmes listes (R16) |
| T13 | Relancer `install.sh` → aucune erreur, aucun objet dupliqué, mot de passe admin inchangé (R17) |
| T14 | Créer un objet via kubectl (alice) → apparaît dans la console sans rechargement (R14, R15) |

---

## 15. Ordre d'implémentation conseillé

1. Squelette du dépôt, Maven multi-module, CI de build et push des images.
2. `model/` + contrôleur `PolyUser` (namespace, quota, RBAC, CNP) ; tests T1, T2, T4.
3. Émission du kubeconfig (après vérification du signer sur Talos).
4. API : authentification, sessions, impersonation, mapping d'erreurs ; T3, T5.
5. Chart Helm + `install.sh` minimal (dès maintenant, pour tester sur le cluster en continu) ; T13.
6. VM (KubeVirt + CDI + catalogue) ; T8.
7. Conteneurs ; T9. Volumes ; T10.
8. Groupes de sécurité et expositions NodePort ; T6, T7.
9. Vue admin et migration ; T11.
10. WebSocket temps réel ; T12, T14.
11. Console React complète.
12. README, page de présentation, bonus.

---

## 16. Points ouverts à valider sur le cluster

| Point | Comment vérifier |
|-------|------------------|
| Le signer `kube-apiserver-client` est actif sur Talos | **Vérifié** (#1) : certificat 90 jours émis et authentifié (ADR 0006) |
| Plage NodePort joignable depuis le réseau de l'école | **Vérifié** (#2) depuis le poste de dev (10.112.0.150) ; à refaire depuis une salle de l'école (ADR 0008) |
| local-path-provisioner fonctionne sur Talos sans `extraMounts` | **Vérifié** (#3), données sous `/var/local-path-provisioner` (ADR 0007) |
| Sélecteurs de labels de namespace dans les règles deny Cilium | **Vérifié** (#4), y compris contre des allow-all des deux tenants (ADR 0009) |
| Identité `world` pour le trafic NodePort externe | **Vérifié** (#4) (ADR 0009) |
| Feature gates KubeVirt v1.10.0 | **Vérifié** (#5) : aucune à activer (ADR 0011) |
| Clonage d'image entre namespaces | **Découvert** (#3) : droits du ServiceAccount `default` du tenant (ADR 0018) |
| Budget mémoire | **Mesuré** (#6) : ≈ 3,6 GiB pour les tenants, surcoût de ≈ 300 Mi par VM, sidecar de console compris (ADR 0011, 0015, 0021) ; à remesurer avec Poly-OpenStack installé (T13) |
| URL publique de l'API Kubernetes pour les kubeconfig | `https://162.38.112.223:6443` (détectée par `install.sh`) |
| Langue de la console (FR ou EN) | Messages de l'API en français, codes stables (ADR 0020) ; console : #63 |

---

## 17. Journal des décisions

| Date | Décision |
|------|----------|
| 2026-12-14 | Cluster Talos existant, Cilium CNI existant, pas de GPU. |
| 2026-12-14 | ~~Stockage Longhorn (StorageClass RWX migratable).~~ Remplacé, voir ADR 0007 ci-dessous. |
| 2026-12-14 | Pas d'IP flottante : NodePort ~~+ Cilium Ingress en hostNetwork~~ (Ingress remplacé, voir ADR 0008). |
| 2026-12-14 | API, contrôleur et PostgreSQL séparés. |
| 2026-12-14 | Toutes les actions de la console passent par l'impersonation, admin compris. |
| 2026-12-14 | Installation par `install.sh` (helm + kubectl), sans helmfile. |
| 2026-12-14 | Compte admin initial créé au démarrage de l'API (pas de Job séparé). |
| 2026-12-14 | Décisions consignées en ADR dans `docs/adr/` ([0001](adr/0001-record-architecture-decisions.md)). |
| 2026-12-14 | Quarkus 3.40, modèles KubeVirt/CDI/Cilium générés depuis les CRD ([0002](adr/0002-stack-and-repository-layout.md)). |
| 2026-12-14 | Stockage : local-path-provisioner au lieu de Longhorn ([0007](adr/0007-storage-local-path.md)). |
| 2026-12-14 | Console exposée en NodePort fixe 30443 au lieu de Cilium Ingress ([0008](adr/0008-console-exposure-nodeport.md)). |
| 2026-12-14 | Isolation par CCNP deny par tenant ; `externalIPs` interdits ([0009](adr/0009-network-isolation.md)). |
| 2026-12-14 | Vérification préalable des quotas et remontée des refus asynchrones ([0011](adr/0011-quotas-and-clear-errors.md)). |
| 2026-12-14 | Certificats 90 jours, pas de réutilisation d'un nom supprimé ([0006](adr/0006-user-credentials-x509-csr.md)). |
| 2026-12-14 | Chart publié en OCI, aucun prérequis Talos ([0014](adr/0014-one-line-installation.md)). |
| 2026-12-14 | Un seul nœud, contrainte définitive : migration implémentée, refusée avec un message clair ([0015](adr/0015-single-node-cluster.md)). |
| 2026-12-14 | Projet renommé Poly-OpenStack, identifiant technique `polyopenstack` ([0017](adr/0017-project-name-poly-openstack.md)). |
| 2026-12-14 | Clonage des images autorisé pour le ServiceAccount `default` de chaque tenant ([0018](adr/0018-image-clone-authorization.md)). |
| 2026-12-15 | La politique de base des tenants admet les pods CDI (`polyopenstack-images`, `cdi`) ([0019](adr/0019-baseline-admits-cdi.md)). |
| 2026-12-15 | Contrôleur : server-side apply, réparation des dérives toutes les 10 min, nom de compte sans `-` final, CRD réappliquée par `install.sh` à chaque exécution (§ 7.1, 8.3, 12.2). |
| 2026-12-17 | `install.sh` : Helm n'installe plus les CRD (`--skip-crds`), le script les applique lui-même (§ 12.2). |
| 2026-12-17 | Erreurs de l'API en français avec codes stables, `?namespace=` transmis à Kubernetes pour tous, session et `PolyUser` vérifiés à chaque requête ([0020](adr/0020-api-errors-and-sessions.md)). |
| 2026-12-17 | Limite mémoire des `virt-launcher` égale à leur demande (label de namespace), vérification préalable des VM sans le nombre de VM ([0021](adr/0021-vm-launcher-limits-and-preflight.md)). |
| 2026-12-17 | Volumes créés par un `DataVolume` vide (hotplug), un seul utilisateur à la fois, `Recreate` pour un Deployment avec volume, pod seul recréé ([0022](adr/0022-volumes-and-attachment.md)). |
| 2026-12-17 | Groupes de sécurité appliqués à chaud ; une exposition possède le groupe qui ouvre son port et disparaît avec sa cible ([0023](adr/0023-security-groups-and-exposures.md)). |
