# 🏦 eBank - Plateforme Bancaire Digitale (Spring Boot & React)

[![CI](https://github.com/youssef-abd/Ebank/actions/workflows/ci.yml/badge.svg)](https://github.com/youssef-abd/Ebank/actions/workflows/ci.yml) ![Status](https://img.shields.io/badge/Status-Completed-success) ![Java](https://img.shields.io/badge/Backend-Spring%20Boot%203-green) ![React](https://img.shields.io/badge/Frontend-React%20%2B%20Vite-blue) ![Database](https://img.shields.io/badge/Database-MySQL-orange)

## 📋 Présentation du Projet
eBank est une application bancaire Full Stack robuste et sécurisée. Elle permet à une banque de digitaliser ses services via deux interfaces distinctes : un **Portail Agent** pour la gestion de la clientèle et des comptes, et un **Espace Client** pour la consultation de solde et les virements.

Le projet a été conçu en respectant les principes d'architecture logicielle modernes (Architecture en couches, principes SOLID, Sécurité Stateless).

### 🌟 Fonctionnalités Clés

#### 👨‍💼 Espace Agent (Back-Office)
*   **Authentification Sécurisée** : Accès réservé aux agents.
*   **Création de Clients** : Formulaire dynamique avec validation métier.
    *   *Feature Spéciale :* Génération automatique des identifiants et **envoi par Email** au client.
*   **Gestion des Comptes** : Création de comptes bancaires avec attribution de RIB et solde initial (3000 MAD).
*   **Vue Globale** : Tableaux de bord pour lister et rechercher clients et comptes.

#### 👤 Espace Client (Banque en ligne)
*   **Tableau de Bord Personnel** :
    *   Visualisation du Solde en temps réel.
    *   Historique des dernières opérations (Débit/Crédit) avec pagination.
*   **Virements entre comptes eBank** : vérification du titulaire et du solde sous verrou, transaction atomique, idempotence (voir la section « Garanties du virement »).
*   **Sécurité** : Gestion de session JWT avec expiration automatique (1h).

---

## 📸 Captures d'écran

Données de démonstration fictives.

| Connexion | Espace client : tableau de bord |
|---|---|
| ![Connexion](docs/screenshots/login.png) | ![Tableau de bord client](docs/screenshots/client-dashboard.png) |
| **Espace client : virement** | **Agent : piste d'audit** |
| ![Virement](docs/screenshots/client-transfer.png) | ![Piste d'audit](docs/screenshots/agent-audit.png) |
| **Agent : comptes** | **Agent : clients** |
| ![Comptes](docs/screenshots/agent-accounts.png) | ![Clients](docs/screenshots/agent-clients.png) |

---

## 🛠️ Architecture Technique

![Architecture : du navigateur à MySQL](docs/architecture.svg)

*Diagramme généré avec [Archify](https://github.com/tt-a1i/archify) à partir du code source.*

### Backend (`ebank-backend`)
*   **Core :** Java 17, Spring Boot 3.2.0
*   **Sécurité :** Spring Security 6, JJWT (JSON Web Token) 0.12.3
*   **Data :** Spring Data JPA, Hibernate, MySQL 8
*   **Outils :** Lombok (Boilerplate reduction), ModelMapper (DTO Mapping)
*   **Tests :** JUnit 5, Mockito, tests d'intégration sur H2 (dont tests de concurrence), CI GitHub Actions

### Frontend (`ebank-frontend`)
*   **Core :** React 18, Vite (Build tool ultra-rapide)
*   **Navigation :** React Router DOM v6 (Protection des routes par Rôle)
*   **HTTP Client :** Axios (avec Interceptors pour l'injection du Token)
*   **Styling :** CSS Modules avec variables CSS modernes (Glassmorphism layout).

---

## 🛡️ Garanties du virement

Chaque garantie ci-dessous est vérifiée par un test d'intégration (`VirementIntegrationTest`, base H2 réelle, sans mock), exécuté à chaque push par la CI.

### 1. Seul le titulaire débite son compte
Le service vérifie que l'utilisateur connecté est le titulaire du compte source (HTTP 403 sinon). Le même contrôle protège la consultation du solde et de l'historique.

### 2. Atomicité
Débit, crédit, historique et audit sont écrits dans une seule transaction (`@Transactional`) : si une étape échoue, rien n'est enregistré.

### 3. Pas de découvert sous charge
Les deux comptes sont lus avec un verrou pessimiste (`SELECT ... FOR UPDATE`) : deux virements simultanés sur le même compte passent l'un après l'autre et le second voit le solde à jour.
*Test : 20 virements de 200 lancés en même temps sur un compte de 3000 → exactement 15 passent, solde final 0.*

### 4. Pas d'interblocage
Les comptes sont toujours verrouillés dans le même ordre (RIB croissant), quel que soit le sens du virement : A→B et B→A simultanés ne peuvent pas s'attendre mutuellement.
*Test : virements croisés en parallèle, tous réussis, total conservé (avec l'ancien ordre « source d'abord », la base détecte un deadlock).*

### 5. Idempotence (header `Idempotency-Key`)
- Un renvoi avec la même clé (après un timeout réseau, par exemple) rejoue la réponse enregistrée : le compte n'est débité qu'une fois. Le frontend garde la même clé tant que l'utilisateur réessaie le même virement.
- La clé est propre à chaque client, et liée à une empreinte SHA-256 du virement : réutiliser une clé pour un autre montant ou un autre destinataire renvoie HTTP 409.
- La clé est réservée en base **avant** de toucher aux soldes, dans la même transaction : une requête concurrente avec la même clé bloque sur la clé primaire puis échoue au lieu de payer deux fois, et le contrôleur rejoue la réponse. Si le virement échoue, la réservation est annulée avec lui.

### Limites connues
- **Base unique** : avec plusieurs bases (microservices), il faudrait un pattern *Saga* ou un *outbox*.
- **Audit des échecs** : l'audit est écrit dans la transaction métier, donc une tentative refusée (solde insuffisant, compte d'un autre client) n'est pas tracée. Il faudrait un journal dans une transaction séparée (`REQUIRES_NEW`).
- **Comptes très sollicités** : le verrou sérialise les virements d'un même compte ; c'est voulu pour la cohérence, mais limite le débit sur un compte unique.
- **Idempotence concurrente** : le cas « deux requêtes identiques au même instant » repose sur la contrainte de clé primaire ; les tests couvrent le renvoi séquentiel, pas ce cas précis.
- **RIB** : seul le format est validé (24 caractères), pas la clé de contrôle.
- **Jeton JWT** stocké dans le `localStorage` du navigateur : simple, mais exposé en cas de faille XSS (un cookie `HttpOnly` serait plus sûr).

---

## 🚀 Installation et Lancement

### Prérequis
*   **Java JDK 17+**
*   **Node.js 18+**
*   **MySQL Server 8+**
*   **Git**

### 1. Cloner le Projet
```bash
git clone https://github.com/youssef-abd/Ebank.git
cd Ebank
```

### 2. Configuration de la Base de Données MySQL
Créez une base de données vide nommée `ebank_db` :
```sql
CREATE DATABASE ebank_db;
```

### 3. Configuration des Variables d'Environnement (Backend)

⚠️ **IMPORTANT** : Le projet utilise des variables d'environnement pour protéger les informations sensibles.

#### Étape 3.1 : Créer le fichier `.env`
Naviguez vers le dossier backend et créez un fichier `.env` à partir du template :
```bash
cd ebank-backend
cp .env.example .env
```

#### Étape 3.2 : Remplir le fichier `.env`
Ouvrez le fichier `.env` et remplissez-le avec **VOS** informations :

```properties
# Configuration MySQL
DB_USERNAME=root
DB_PASSWORD=votre_mot_de_passe_mysql

# Configuration SMTP (Optionnel pour les tests)
MAIL_USERNAME=votre.email@gmail.com
MAIL_PASSWORD=votre_mot_de_passe_application_gmail

# Clé JWT : à générer (Base64, au moins 32 octets), voir ci-dessous
JWT_SECRET=
```

**Notes :**
*   Pour `MAIL_PASSWORD`, vous devez générer un **"Mot de passe d'application"** depuis votre compte Google (Sécurité → Validation en deux étapes → Mots de passe des applications).
*   Le mot de passe d'un nouveau client lui est envoyé **uniquement par email** (il n'est jamais écrit dans les logs) : sans SMTP configuré, le client ne peut pas se connecter.
*   Pour `JWT_SECRET`, générez votre propre clé, par exemple `openssl rand -base64 48`. Ne réutilisez jamais une clé d'exemple trouvée en ligne.

### 4. Lancement du Backend
```bash
cd ebank-backend
mvn spring-boot:run
```
*Le backend démarrera sur le port **8080**.*

### 5. Lancement du Frontend
Ouvrez un **nouveau terminal** :
```bash
cd ebank-frontend
npm install
npm run dev
```
*Le frontend sera accessible sur **http://localhost:5173**.*

---

## 🔐 Identifiants de Test (Démarrage Rapide)
Au lancement, l'application crée automatiquement un Agent par défaut :
*   **Login :** `admin`
*   **Password :** `admin`

Connectez-vous avec cet agent pour créer vos premiers clients !

---

## 🧪 Lancer les Tests
```bash
cd ebank-backend
mvn test
```
Les tests n'ont besoin ni de MySQL ni du fichier `.env` : ils tournent sur une base H2 en mémoire (mode MySQL) avec une clé JWT aléatoire. La CI GitHub Actions lance ces tests et le build du frontend à chaque push.

---

## 📄 Licence
Ce projet est sous licence MIT.

---
