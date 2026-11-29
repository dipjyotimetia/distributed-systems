package transactions

import "encoding/json"

// modeledRejection accepts a non-empty JSON object whose values are all strings,
// which covers both the insufficient-funds body and a field-error map. Any other
// JSON body stays out of JSON400. Callers tell the two shapes apart afterwards
// with insufficientFunds and fieldErrors.
func modeledRejection(body []byte) (*Rejection, bool) {
	var object map[string]json.RawMessage
	if err := json.Unmarshal(body, &object); err != nil || len(object) == 0 {
		return nil, false
	}
	for _, value := range object {
		var text string
		if err := json.Unmarshal(value, &text); err != nil {
			return nil, false
		}
	}
	return rejection(body)
}

func rejection(body []byte) (*Rejection, bool) {
	var parsed Rejection
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, false
	}
	return &parsed, true
}
