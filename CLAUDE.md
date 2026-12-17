# Poly-OpenStack

Cloud privé en libre-service sur Kubernetes (projet DO4, Polytech Montpellier) : console React,
API REST Quarkus, contrôleur Quarkus `PolyUser`, VM via KubeVirt, sur un cluster Talos avec Cilium.

La spécification fait foi : @docs/ARCHITECTURE.md
Les décisions et leur justification : `docs/adr/` (index : `docs/adr/README.md`).
Le sujet officiel : `docs/2026-do4-kubevirt-projet-polycloud.pdf`.

## Règles impératives

1. **Kubernetes est la source de vérité.** Aucune donnée métier (utilisateurs, quotas, VM,
   volumes…) hors Kubernetes. PostgreSQL ne contient que `credentials`, `sessions`, `audit_log`.
   Pas de cache pour répondre aux `GET` : chaque lecture interroge l'API Kubernetes.
2. **Kubernetes applique les droits.** Toute requête de la console vers Kubernetes passe par un
   client **impersoné** (`polyopenstack:<name>` + groupe `polyopenstack:users` ou `polyopenstack:admins`).
   Ne jamais utiliser le ServiceAccount de l'API pour agir au nom d'un utilisateur. Ne jamais
   impersoner une valeur fournie par le client : uniquement le `sub` du JWT, après vérification
   que le `PolyUser` existe.
3. **Le contrôleur n'approuve que ses propres CSR**, avec un sujet exactement
   `CN=polyopenstack:<name>`, `O=polyopenstack:users|polyopenstack:admins`.
4. **Tout est idempotent** : réconciliation, `install.sh`, création du compte admin initial.
   Relancer ne doit ni casser ni dupliquer.
5. **Pas d'IP flottante** : exposition par Service `NodePort`, jamais `LoadBalancer`, jamais
   d'Ingress (Cilium Ingress est désactivé). La console est en NodePort fixe 30443 (ADR 0008).
6. Pas de GPU : ne pas ajouter de code ou de composant GPU.
7. Ne pas modifier la configuration Talos ni reconfigurer Cilium : l'installation doit marcher sur
   un cluster nu (ADR 0014). Pas de composant qui exige une extension Talos (ex. Longhorn).
8. **Toute décision structurante = un ADR** (`docs/adr/template.md`, numéro suivant, index à
   jour), la section concernée de `docs/ARCHITECTURE.md` mise à jour dans le même commit, et une
   ligne au « Journal des décisions » (§ 17). Un ADR accepté n'est jamais réécrit : on le remplace.
9. Isolation réseau : ne jamais compter sur les politiques du namespace utilisateur (l'utilisateur
   peut en écrire) ; l'isolation inter-tenants repose sur la CCNP deny par tenant (ADR 0009).

## Cluster réel

- **Un seul nœud, contrainte définitive** (pas d'autre machine) : ne pas proposer d'en ajouter ;
  la migration à chaud est codée mais refusée proprement (ADR 0015). Nœud `dungbomb-1` (162.38.112.223), Talos v1.14.7, Kubernetes v1.36.1 : 6 vCPU,
  7,4 GiB (≈ 3,9 GiB libres), disque 34 Go (≈ 25 GiB libres). Dimensionner en conséquence
  (requests/limits serrés, pas d'anti-affinité qui laisserait des réplicas `Pending`).
- Installés : Cilium (KPR, tunnel VXLAN), KubeVirt v1.10.0 (adopté par `install.sh`),
  local-path-provisioner (StorageClass par défaut `local-path`, données sous `/var`), CDI v1.67.0.
  Absents : metrics-server, IngressClass. Résultats des vérifications M0 : `tests/spikes/` et ADR.
- Pièges connus : le clonage d'image est autorisé sur le ServiceAccount `default` du namespace de
  la VM (ADR 0018) ; un NodePort ne répond que quelques secondes après le `Ready` (réessayer) ;
  une VM coûte ≈ 300 Mi de plus que sa mémoire invitée (ADR 0021) ; un PVC vide ne s'attache pas à
  chaud à une VM, il lui faut un `disk.img` (`DataVolume` `blank`, ADR 0022).
- Identifiants dans `config/` (kubeconfig admin, talosconfig) : **ignorés par git, ne jamais les
  committer ni les copier ailleurs**. Utiliser `KUBECONFIG=config/kubeconfig`,
  `TALOSCONFIG=config/talosconfig`.
- Lecture libre (`get`, `describe`, `logs`, `talosctl get`). **Demander avant toute commande qui
  modifie le cluster** (`apply`, `delete`, `helm install`, `install.sh`, CSR de test…).

## Stack

- Java 21, Quarkus **3.40** (platform BOM + operator SDK BOM). Maven multi-module : `model`
  (indexé par Jandex), `operator`, `api`. Modèles KubeVirt/CDI/Cilium : générés depuis les CRD
  (`java-generator-maven-plugin`) ou `GenericKubernetesResource` — `io.fabric8:kubevirt-client`
  n'existe plus en fabric8 7.x.
- La CRD `PolyUser` est générée par le build du contrôleur
  (`operator/target/kubernetes/polyusers.polyopenstack.polytech.fr-v1.yml`) et copiée dans
  `deploy/charts/polyopenstack/crds/` (par la CI ; à recopier à la main si `model/` change).
- Console : React + Vite + TypeScript + TanStack Query + React Router, servie par Nginx qui
  reverse-proxy `/api` et `/ws` (`console/nginx.conf`).
- Déploiement : chart Helm `deploy/charts/polyopenstack` (publié en OCI sur GHCR), `install.sh`
  POSIX `sh` (versions épinglées en tête, synchronisées avec `deploy/addons/versions.env`).
- Images et chart : `ghcr.io/dimmarr/…` (GHCR exige des minuscules), construits par
  `.github/workflows/ci.yml`. Dépôt : https://github.com/DimMarr/poly-openstack.

## Conventions

- Code, identifiants, commentaires, commits, ADR et README en anglais. `docs/ARCHITECTURE.md`
  reste en français. Messages d'erreur renvoyés à la console : langue à décider (§ 16).
- Commits : Conventional Commits, une seule ligne.
- Noms et labels Kubernetes : § 7 de la spec (groupe `polyopenstack.polytech.fr`, namespaces
  `user-<name>`, label `app.kubernetes.io/managed-by=polyopenstack` sur tout objet créé).
- Chaque fonctionnalité est livrée avec son test d'acceptation de la § 14 dans
  `tests/e2e/tN.sh`.

## Commandes

```bash
./mvnw verify                         # build + tests Java
./mvnw quarkus:dev -pl api            # API en dev (kubeconfig local, PostgreSQL Dev Services)
./mvnw quarkus:dev -pl operator       # contrôleur en dev
cd console && npm run dev             # console (proxy /api et /ws vers :8080)
helm lint deploy/charts/polyopenstack     # chart
sh -n install.sh                      # syntaxe du script d'installation
deploy/addons/check-versions.sh       # versions épinglées d'install.sh = deploy/addons/versions.env
POLYOPENSTACK_SRC=$PWD POLYOPENSTACK_CHART=deploy/charts/polyopenstack ./install.sh   # installe depuis le dépôt (modifie le cluster)
./install.sh install_cdi …            # une seule étape (développement)
tests/spikes/m0-*.sh                  # vérifications M0 (modifient le cluster)
tests/e2e/run.sh [T1 …]               # tests d'acceptation
tests/e2e/rbac-admission.sh           # RBAC § 9.2 et ValidatingAdmissionPolicies (modifie le cluster)
```
