// @ts-check
import { defineConfig } from 'astro/config';
import starlight from '@astrojs/starlight';
import starlightLlmsTxt from 'starlight-llms-txt';
import starlightSidebarTopics from 'starlight-sidebar-topics';
import { apiTopics } from './scripts/lib/sidebar.mjs';
import { readFileSync } from 'node:fs';

// The released version, for the header badge. js/package.json is the source of
// truth by proxy: release.yml's `preflight` fails the run if the six manifests
// disagree, so any one of them is the version.
const toolnexusVersion = JSON.parse(readFileSync('../js/package.json', 'utf8')).version;

// Project GitHub Pages: https://muthuishere.github.io/toolnexus
// https://astro.build/config
export default defineConfig({
	vite: { define: { __TOOLNEXUS_VERSION__: JSON.stringify(toolnexusVersion) } },
	site: 'https://muthuishere.github.io',
	base: '/toolnexus',
	// The old "One demo, five sources" page duplicated the quickstart; published
	// links to it must not 404.
	// The live-harness page moved out of Scenarios into its own section; published
	// links to the old slug must not 404.
	redirects: {
		'/demo': '/toolnexus/quickstart/',
		'/scenarios/harness-live': '/toolnexus/harness/live/',
	},
	integrations: [
		starlight({
			title: 'Toolnexus AI SDK',
			// The mark: three tool connectors converging on one hub that points forward.
			logo: { light: './src/assets/logo-light.svg', dark: './src/assets/logo-dark.svg' },
			favicon: '/favicon.svg',
			head: [
				{ tag: 'link', attrs: { rel: 'icon', href: '/toolnexus/favicon.ico', sizes: '32x32' } },
				{ tag: 'link', attrs: { rel: 'icon', type: 'image/png', href: '/toolnexus/favicon-32.png', sizes: '32x32' } },
				{ tag: 'link', attrs: { rel: 'apple-touch-icon', href: '/toolnexus/apple-touch-icon.png' } },
			],
			// Remove the right-hand "On this page" table of contents site-wide.
			tableOfContents: false,
			description:
				'Your LLM, with MCP tools and agent skills built in — in 3 lines, in 8 languages. Vendor-neutral, byte-identical across JavaScript, Python, Go, Java, C#, Elixir, Clojure and Rust.',
			plugins: [
				starlightLlmsTxt({
					projectName: 'toolnexus',
					description:
						'A small, vendor-neutral library that gives any LLM dynamic tool-calling: an MCP host, agent skills, native + HTTP + built-in tools, remote A2A agents, a human-in-the-loop suspension layer, and a unified client loop — byte-identical across JavaScript, Python, Go, Java, C#, Elixir, Clojure and Rust — all eight published to their registries.',
					details:
						'toolnexus unifies every tool source (MCP servers, agent skills, your own functions via defineTool, HTTP/REST endpoints, built-in shell/file tools, and remote A2A agents) behind one Tool interface, emits schema in OpenAI/Anthropic/Gemini formats, and ships a client with a built-in tool-calling loop (skills injection, parallel + chained calls, hooks, streaming, retries, conversation memory, observability). The same examples/ fixtures produce identical behavior in all eight ports, each held to the full tier by a shared conformance gate. The Rust port is async on tokio. The Clojure port runs one .cljc source tree on both the JVM and cljgo, published to Clojars.',
					// One plain-markdown file per recipe set, listed in llms.txt, so a coding agent can
					// fetch exactly the in-process client recipes (/_llms-txt/in-process-client.txt).
					customSets: [
						{
							label: 'In-process client',
							description:
								'Copy-pasteable recipes in all eight ports: createInProcessClient, serving a toolkit to an agent (asMcpServer), driving any ACP agent, one CLI process per turn, and how to extend them.',
							paths: ['in-process-client', 'in-process-client/**'],
						},
					],
				}),
				// Splits the whole site into topics, each with its own dedicated sidebar (switchable
				// via the topic picker at the top of the nav): the main "Docs" topic below, plus one
				// topic per language for the API reference — so /api/go/ no longer shows all six
				// languages' trees nested (collapsed) alongside Go's own.
				starlightSidebarTopics(
					[
						{
							label: 'Docs',
							link: 'quickstart/',
							items: [
								{
									label: 'Start here',
									items: [
										{ label: 'Quickstart', slug: 'quickstart' },
									],
								},
								{
									label: 'Scenarios — full builds',
									items: [
										{ label: 'Which scenario?', slug: 'scenarios' },
										{ label: 'A coding agent', slug: 'scenarios/coding-agent' },
										{ label: 'A persona assistant', slug: 'scenarios/persona-assistant' },
										{ label: 'A research orchestrator', slug: 'scenarios/research-orchestrator' },
										{ label: 'A support agent', slug: 'scenarios/support-agent' },
										{ label: 'A self-improving agent', slug: 'scenarios/self-improving-agent' },
										{ label: 'A verify-before-commit gate', slug: 'scenarios/verify-gate' },
										{ label: 'Test scout (judge pipeline)', slug: 'scenarios/testscout' },
									],
								},
								{
									label: 'Harness & loop',
									items: [
										{ label: 'Harness & loop', slug: 'harness' },
										{ label: 'Completion gate & guardrails', slug: 'harness/completion-gate' },
										{ label: 'Proved on live models', slug: 'harness/live' },
									],
								},
								{
									label: 'Harness styles',
									items: [
										{ label: 'Default, freehand or codemode', slug: 'harness-styles' },
										{ label: 'The harness seam', slug: 'harness-styles/seam' },
										{ label: 'Freehand', slug: 'harness-styles/freehand' },
										{ label: 'CodeMode', slug: 'harness-styles/codemode' },
										{ label: 'Migrate CodeMode scripts', slug: 'harness-styles/migrate-codemode' },
										{ label: 'Long runs', slug: 'harness-styles/long-runs' },
									{ label: 'Decision guide', slug: 'harness-styles/guide' },
									{ label: 'Real-world examples', slug: 'harness-styles/examples' },
									{ label: 'Measured benchmark', slug: 'harness-styles/benchmark' },
									],
								},
								{
									label: 'Typed decisions',
									items: [
										{ label: 'What a Classifier is', slug: 'judge' },
										{ label: 'The encoding rules', slug: 'judge/encoding' },
										{ label: 'Backends & configuration', slug: 'judge/backends' },
										{ label: 'Judge — measured live', slug: 'harness/judge-live' },
									],
								},
								{
									label: 'Cookbook',
									items: [
										{ label: 'Zero to agent', slug: 'cookbook/zero-to-agent' },
										{ label: 'MCP servers', slug: 'cookbook/mcp-servers' },
										{ label: 'Hosted MCP & OAuth', slug: 'cookbook/mcp-oauth' },
										{ label: 'Agent skills', slug: 'cookbook/agent-skills' },
										{ label: 'Native tools', slug: 'cookbook/native-tool' },
										{ label: 'HTTP / REST tools', slug: 'cookbook/http-tool' },
										{ label: 'Enable / disable tools', slug: 'cookbook/enable-disable-tools' },
										{ label: 'Attachments & multimodal', slug: 'cookbook/attachments' },
										{ label: 'Images, video & speech', slug: 'cookbook/media' },
										{ label: 'Grok, Codex & Antigravity media', slug: 'cookbook/cli-media-setup' },
										{ label: 'Bring your own HTTP client', slug: 'cookbook/bring-your-own-http-client' },
										{ label: 'Run without a model (mock server)', slug: 'cookbook/mock-server' },
										{ label: 'Local & in-process models', slug: 'cookbook/local-and-in-process-models' },
										{ label: 'Fail fast, or retry', slug: 'cookbook/fail-fast-or-retry' },
										{ label: 'API key by host', slug: 'cookbook/api-key-by-host' },
										{ label: 'Tool scheduling', slug: 'cookbook/tool-scheduling' },
										{ label: 'Prompt cache & tool tiers', slug: 'cookbook/prompt-cache-and-tool-tiers' },
										{ label: 'Host hooks & opt-in builtins', slug: 'cookbook/host-hooks' },
										{ label: 'ACP host hooks (Go)', slug: 'cookbook/acp-hooks' },
										{ label: 'Multi-turn memory', slug: 'cookbook/memory' },
										{ label: 'Sub-agents & teams', slug: 'cookbook/subagents' },
										{ label: 'Typed decisions (judge)', slug: 'cookbook/judge' },
									],
								},
								{
									label: 'In-process client',
									items: [
										{ label: 'Overview', slug: 'in-process-client' },
										{ label: 'Recipe: ACP agent', slug: 'in-process-client/acp-agent' },
										{ label: 'Recipe: one-shot CLI', slug: 'in-process-client/one-shot-cli' },
										{ label: 'Extend it', slug: 'in-process-client/extend' },
									],
								},
								{
									label: 'Benchmarks & comparison',
									items: [
										{ label: 'Where toolnexus stands — Nov 2026', slug: 'standing-2026-11' },
										{ label: 'Comparison — Spring AI · LangGraph · ADK · Mastra', slug: 'comparison' },
										{ label: 'Performance benchmarks', slug: 'performance' },
										{ label: 'Resilience benchmark', slug: 'resilience' },
									],
								},
								{
									label: 'Concepts',
									items: [{ label: 'A tool is a tool is a tool', slug: 'concepts' }],
								},
								{
									label: 'Tool sources',
									items: [
										{ label: 'MCP servers', slug: 'mcp' },
										{ label: 'Agent skills', slug: 'skills' },
										{ label: 'Native tools — your functions', slug: 'native' },
										{ label: 'HTTP / REST tools', slug: 'http' },
										{ label: 'Built-in tools', slug: 'builtins' },
										{ label: 'A2A — remote agents', slug: 'a2a' },
										{ label: 'Media generation', slug: 'media' },
										{ label: 'Sub-agents & teams', slug: 'subagents' },
										{ label: 'Persona agents', slug: 'persona-agents' },
										{ label: 'Dreaming', slug: 'dreaming' },
										{ label: 'Suspension & the human loop', slug: 'suspension' },
									],
								},
								{
									label: 'The client & loop',
									items: [
										{ label: 'Memory & conversations', slug: 'memory' },
										{ label: 'Streaming & hooks', slug: 'streaming' },
										{ label: 'Observability & metrics', slug: 'observability' },
									],
								},
								{
									label: 'API Reference',
									items: [{ label: 'All languages — the surface', slug: 'api' }],
								},
								{
									label: 'Reference',
									items: [
										{ label: 'Install — all eight languages', slug: 'install' },
										{ label: 'Ecosystem & references', slug: 'references' },
									],
								},
							],
						},
						...apiTopics(),
					],
					// The homepage uses `template: splash` and never renders a sidebar.
					{ exclude: ['index'] },
				),
			],
			customCss: [
				'@fontsource-variable/source-sans-3',
				'@fontsource-variable/source-serif-4/opsz.css',
				'@fontsource-variable/jetbrains-mono',
				'./src/styles/theme.css',
			],
			// Code blocks set like plates in a manual: paper/slate ground matched to the
			// page theme, square corners, the mono face from the theme.
			expressiveCode: {
				themes: ['github-dark-default', 'github-light'],
				styleOverrides: {
					borderRadius: '2px',
					borderColor: 'var(--sl-color-hairline)',
					codeFontFamily: 'var(--sl-font-mono)',
					uiFontFamily: 'var(--sl-font)',
					codeFontSize: '0.875rem',
					codeBackground: ({ theme }) => (theme.type === 'dark' ? '#151c1a' : '#f4f6f5'),
					frames: {
						editorTabBarBackground: ({ theme }) => (theme.type === 'dark' ? '#121816' : '#fbfcfb'),
						editorActiveTabBackground: ({ theme }) => (theme.type === 'dark' ? '#151c1a' : '#f4f6f5'),
						terminalTitlebarBackground: ({ theme }) => (theme.type === 'dark' ? '#121816' : '#fbfcfb'),
						terminalBackground: ({ theme }) => (theme.type === 'dark' ? '#151c1a' : '#f4f6f5'),
						frameBoxShadowCssValue: 'none',
					},
				},
			},
			social: [
				{ icon: 'github', label: 'GitHub', href: 'https://github.com/muthuishere/toolnexus' },
			],
			components: {
				// Suppresses starlight-sidebar-topics' default topic picker (which would list all
				// six language topics at the top of every sidebar) — see Sidebar.astro.
				Sidebar: './src/components/Sidebar.astro',
				// Adds a language picker next to the theme select — see Header.astro.
				Header: './src/components/Header.astro',
			},
		}),
	],
});
