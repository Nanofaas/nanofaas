package nanofaas

type InvocationRequest struct {
	Input    any               `json:"input"`
	Metadata map[string]string `json:"metadata,omitempty"`
	Headers  map[string]string `json:"headers,omitempty"`
}

type ErrorInfo struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

// HandlerResponse is the optional envelope a handler may return instead of a plain value, to
// control the HTTP status code, response headers, and the base64 encoding marker.
//
// Detection is nominal: the runtime type-switches on this exact struct type. A handler returning
// any other value keeps today's behavior (implicit 200, no extra headers).
type HandlerResponse struct {
	Output     any
	StatusCode int
	Headers    map[string]string
	Encoding   string
}

// NewHandlerResponse builds an envelope with no headers and no encoding marker.
func NewHandlerResponse(output any, statusCode int) HandlerResponse {
	return HandlerResponse{Output: output, StatusCode: statusCode}
}
