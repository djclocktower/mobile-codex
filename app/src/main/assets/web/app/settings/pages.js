/* The settings pages, and what can be found in them by name (Ctrl+K). */
export const PAGES = [
  {id: 'agents', icon: 'team', label: 'Agents', about: 'Accounts, models and usage'},
  {id: 'general', icon: 'settings', label: 'General', about: 'Theme, text size, notifications, instructions'},
  {id: 'tools', icon: 'tool', label: 'Tools', about: 'Skills, plugins and what agents can use'},
  {id: 'about', icon: 'info', label: 'About', about: 'Version, updates and help'},
];
/* [name, page, section, other words] */
export const FIND = [
  ['Claude account and model', 'agents', 'claude', 'sign out anthropic effort default'], ['Codex account and model', 'agents', 'codex', 'sign out switch chatgpt openai effort fast default'], ['Gemini account and model', 'agents', 'gemini', 'sign out google default'],
  ['GitHub account', 'agents', 'github', 'repository connect sign out token code'], ['Usage limits', 'agents', '', 'quota remaining reset'], ['Theme', 'general', 'look', 'dark light appearance'], ['Text size', 'general', 'look', 'font bigger smaller zoom'],
  ['Notifications', 'general', 'notifications', 'alerts vibration'], ['Instructions for all chats', 'general', 'instructions', 'custom personal prompt agents.md claude.md'],
  ['Skills', 'tools', 'skills', 'import'], ['Plugins', 'tools', 'plugins', 'install browse'], ['Connectors', 'tools', 'connectors', 'mcp server'], ['Developer tools', 'tools', 'devtools', 'git node python linux'],
  ['Updates', 'about', 'updates', 'version download'], ['Report a problem', 'about', 'help', 'bug issue feedback'], ['Licenses', 'about', 'help', 'open source'],
];
