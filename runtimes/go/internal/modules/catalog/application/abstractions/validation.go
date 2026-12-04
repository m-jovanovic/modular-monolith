package abstractions

import "regexp"

var SlugAndSKURegex = regexp.MustCompile(`^[a-zA-Z0-9-]+$`)
