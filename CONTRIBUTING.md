# Contributing to Backend Observability Plugin

Thank you for your interest in contributing! This document provides guidelines for contributing to the backend observability plugin for Claude Code.

## Ways to Contribute

### 1. Add New Platform Support

Add observability guidance for additional languages/frameworks:

1. Create platform guide in `references/platforms/{platform}/`
2. Add code templates in `references/templates/{platform}/`
3. Add hooks for anti-pattern detection in `hooks/hooks.json`
4. Update README.md to list the new platform

### 2. Add New Vendor Integration

Add support for additional observability vendors:

1. Create vendor guide in `references/vendors/{vendor}.md`
2. Include setup instructions, SDK usage, and best practices
3. Add vendor-specific patterns if applicable

### 3. Improve Existing Content

- Fix errors or outdated information
- Add missing examples or clarifications
- Improve code templates with better patterns

### 4. Add New Patterns

Add resilience or observability patterns:

1. Create pattern file in `references/patterns/{pattern}.md`
2. Include problem statement, solution, and multi-language examples
3. Reference related patterns

## Content Guidelines

### Code Examples

- Provide examples in multiple languages when possible
- Show both BAD (anti-pattern) and GOOD (correct) approaches
- Include comments explaining key decisions
- Keep examples focused and minimal

### Documentation

- Use clear, concise language
- Start with the problem being solved
- Include practical, copy-paste ready code
- Reference related documentation

### Anti-Patterns

When documenting anti-patterns:

1. Clearly explain why it's problematic
2. Show the impact (cost, performance, reliability)
3. Provide the correct alternative
4. Include real-world context

## Pull Request Process

1. **Fork** the repository
2. **Create a branch** for your changes
3. **Make your changes** following the guidelines above
4. **Test** that your markdown renders correctly
5. **Submit a PR** with a clear description of changes

### PR Description Template

```markdown
## Summary
Brief description of what this PR adds or changes.

## Type of Change
- [ ] New platform support
- [ ] New vendor integration
- [ ] New pattern/methodology
- [ ] Bug fix / correction
- [ ] Documentation improvement

## Checklist
- [ ] Code examples are tested and working
- [ ] Documentation follows existing style
- [ ] README updated if needed
- [ ] No sensitive data in examples
```

## File Structure

When adding new content, follow the existing structure:

```
references/
├── methodology/     # Observability methodologies (RED, USE, etc.)
├── platforms/       # Language/framework specific guides
│   └── {platform}/
│       ├── overview.md
│       ├── tracing.md
│       ├── metrics.md
│       └── logging.md
├── vendors/         # Vendor integration guides
├── patterns/        # Resilience and observability patterns
└── templates/       # Ready-to-use code templates
    └── {platform}/
        ├── middleware.{ext}
        ├── database.{ext}
        └── healthcheck.{ext}
```

## Code of Conduct

- Be respectful and constructive
- Focus on the technical merits
- Welcome newcomers and help them contribute

## Questions?

Open an issue for questions or discussion about potential contributions.
