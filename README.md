# DevPilot
AI code assistant that connects to your GitHub repositories, indexes source code into PostgreSQL + pgvector with Gemini embeddings, and lets you chat with your codebase using streaming RAG answers and clickable source citations.
# DevPilot

DevPilot is a full-stack Retrieval-Augmented Generation (RAG) assistant for GitHub repositories. Sign in with GitHub, index public or private repositories into PostgreSQL (`pgvector`), and ask technical questions grounded directly in your codebase with real-time streaming responses and clickable file citations.

## Features

- **GitHub OAuth2 Authentication:** Sign in with GitHub (`read:user`, `repo`) with encrypted token storage and HTTP-only session cookies (`DEVPILOT_SESSION`).
- **Repository Sync & Filtering:** Sync public and private GitHub repositories, search by name/description/language, and filter by visibility or indexing status.
- **Asynchronous Code Indexing:**
  - Filters out build outputs, lockfiles, dotfiles, and oversized files (`CodeFileFilter`).
  - Splits source code into token-based chunks (`CodeChunker`) with file path, language, and chunk metadata.
  - Embeds chunks in bounded batches using Google Gemini (`gemini-embedding-001`) with `pgvector` storage, live progress polling, `429` rate-limit backoff retries, and **in-progress indexing cancellation**.
- **Streaming RAG Chat & Citations:**
  - Retrieves the top matching code chunks per repository from `pgvector`.
  - Streams assistant replies over Server-Sent Events (SSE) using an OpenAI-compatible chat model.
  - Persists chat sessions/messages and renders clickable GitHub links for cited files.

## Tech Stack

- **Frontend (`client/`):** Next.js 16, React 19, TypeScript, TanStack Query, Tailwind CSS v4, Base UI / shadcn
- **Backend (`backend/`):** Java 21, Spring Boot 4.1, Spring Security OAuth2 Client, Spring Data JPA, Spring AI 2.0
- **Database (`docker/`):** PostgreSQL 16 + `pgvector` (via Docker Compose)
- **AI Providers:** Google Gemini Embeddings (`spring-ai-starter-model-google-genai-embedding`) + OpenAI-compatible Chat (`spring-ai-starter-model-openai`)

## Prerequisites

- Docker & Docker Compose
- Java 21+ & Maven (`mvn`)
- Node.js 20+ & npm
- A [GitHub OAuth App](https://github.com/settings/developers) (Callback URL: `http://localhost:8080/login/oauth2/code/github`)
- A Gemini API key ([Google AI Studio](https://aistudio.google.com/)) and an OpenAI-compatible API key

## Getting Started

### 1. Start PostgreSQL + pgvector
```bash
docker compose up -d
```

### 2. Configure Backend Environment (`backend/.env`)
```env
GITHUB_CLIENT_ID=your_github_client_id
GITHUB_CLIENT_SECRET=your_github_client_secret
GEMINI_API_KEY=your_gemini_api_key
OPENROUTER_API_KEY=your_chat_api_key
```

### 3. Run the Backend
```bash
cd backend
mvn spring-boot:run
```
Runs on `http://localhost:8080`.

### 4. Run the Frontend
```bash
cd client
npm install
npm run dev
```
Open `http://localhost:3000`.
